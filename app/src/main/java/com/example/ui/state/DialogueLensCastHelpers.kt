package com.example.ui.state

import com.example.data.ai.AiCastSlotAssignment
import com.example.data.ai.AiTranscribedCue
import com.example.data.model.DialogueEvent
import com.example.data.model.DialogueLensProject
import com.example.data.model.DialogueType
import com.example.data.model.PlacementMode
import com.example.data.model.Speaker
import com.example.data.model.SpeakerColorOrder

/**
 * Reconciles a chunk's local A..L speaker slot labels against the live project roster BEFORE merging
 * cast updates or creating turnHints so concurrent workers or window-local slot renumbering never map
 * cues or names onto the wrong person's slot.
 */
internal fun reconcileWindowOutcomeSpeakersAndCues(
    existingSpeakers: List<Speaker>,
    cues: List<AiTranscribedCue>,
    speakerUpdates: List<AiCastSlotAssignment>,
): Triple<List<AiTranscribedCue>, List<AiCastSlotAssignment>, Map<String, String>> {
    val validSlots = listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L")
    if (speakerUpdates.isEmpty()) {
        return Triple(cues, speakerUpdates, emptyMap())
    }

    fun normalizeNameForMatch(raw: String): String =
        raw.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "")

    fun isGenericSpeakerName(raw: String): Boolean {
        val t = raw.trim().lowercase()
        return t.isBlank() ||
            t.matches(Regex("^(speaker|host|guest|panelist|narrator|person)\\s*[a-z0-9]*$"))
    }

    fun namesMatch(incomingRaw: String, existing: Speaker): Boolean {
        if (isGenericSpeakerName(incomingRaw)) return false
        val inNorm = normalizeNameForMatch(incomingRaw)
        if (inNorm.length < 3) return false
        val candidates = (listOf(existing.displayName) + existing.previousNames)
            .filter { !isGenericSpeakerName(it) }
            .map { normalizeNameForMatch(it) }
        return candidates.any { exNorm ->
            exNorm == inNorm ||
                (exNorm.length >= 5 && inNorm.length >= 5 && (exNorm.contains(inNorm) || inNorm.contains(exNorm)))
        }
    }

    fun slotIsOccupied(spk: Speaker?): Boolean {
        if (spk == null) return false
        return spk.isLocked ||
            spk.isConfirmedCharacter ||
            spk.hasDistinctCharacterName ||
            spk.visualVoiceNotes.isNotBlank()
    }

    val existingBySlot = validSlots.associateWith { slot ->
        val idx = slot.first() - 'A'
        existingSpeakers.getOrNull(idx)
    }

    val slotRemap = mutableMapOf<String, String>()
    val claimedTargetSlots = mutableSetOf<String>()
    val pendingAssignments = mutableListOf<AiCastSlotAssignment>()

    // Pass 1: Lock exact or near-exact character name matches onto their established project slot
    for (assignment in speakerUpdates) {
        val localSlot = assignment.slot.trim().uppercase()
        if (localSlot !in validSlots) continue

        // Prefer matching existing slot at same letter first if names match, else scan roster
        val sameSlotExisting = existingBySlot[localSlot]
        val matchedSlot = if (sameSlotExisting != null && namesMatch(assignment.displayName, sameSlotExisting)) {
            localSlot
        } else {
            validSlots.firstOrNull { candidateSlot ->
                candidateSlot !in claimedTargetSlots &&
                    existingBySlot[candidateSlot]?.let { namesMatch(assignment.displayName, it) } == true
            }
        }

        if (matchedSlot != null && matchedSlot !in claimedTargetSlots) {
            slotRemap[localSlot] = matchedSlot
            claimedTargetSlots.add(matchedSlot)
        } else {
            pendingAssignments.add(assignment)
        }
    }

    // Pass 2: Place remaining new/unnamed assignments, relocating away from occupied non-matching slots
    for (assignment in pendingAssignments) {
        val localSlot = assignment.slot.trim().uppercase()
        if (localSlot in slotRemap) continue

        val existingAtLocal = existingBySlot[localSlot]
        val localHasDifferentDistinctSpeaker = existingAtLocal != null && (
            existingAtLocal.isLocked ||
                existingAtLocal.isConfirmedCharacter ||
                existingAtLocal.hasDistinctCharacterName ||
                (existingAtLocal.visualVoiceNotes.isNotBlank() &&
                    assignment.visualVoiceNotes.isNotBlank() &&
                    !existingAtLocal.visualVoiceNotes.equals(assignment.visualVoiceNotes.trim(), ignoreCase = true))
            )

        val targetSlot = if (localSlot !in claimedTargetSlots && !localHasDifferentDistinctSpeaker) {
            localSlot
        } else {
            validSlots.firstOrNull { cand ->
                cand !in claimedTargetSlots && !slotIsOccupied(existingBySlot[cand])
            } ?: validSlots.firstOrNull { cand ->
                cand !in claimedTargetSlots && existingBySlot[cand]?.isLocked != true
            } ?: localSlot
        }
        slotRemap[localSlot] = targetSlot
        claimedTargetSlots.add(targetSlot)
    }

    val remappedUpdates = speakerUpdates
        .mapNotNull { assignment ->
            val localSlot = assignment.slot.trim().uppercase()
            val mapped = slotRemap[localSlot] ?: localSlot
            if (mapped !in validSlots) null else assignment.copy(slot = mapped)
        }
        .groupBy { it.slot }
        .values
        .map { group ->
            group.maxByOrNull { item ->
                (if (item.isVisuallyConfirmed) 4 else 0) +
                    (if (!item.isRolePlaceholder) 2 else 0) +
                    if (item.displayName.isNotBlank()) 1 else 0
            } ?: group.first()
        }

    val remappedCues = cues.map { cue ->
        val rawSlot = cue.suggestedSpeakerSlot.trim().uppercase()
        val mapped = slotRemap[rawSlot] ?: rawSlot
        if (mapped == cue.suggestedSpeakerSlot) cue else cue.copy(suggestedSpeakerSlot = mapped)
    }

    return Triple(remappedCues, remappedUpdates, slotRemap.toMap())
}

internal fun mergeCastSlotAssignments(
    project: DialogueLensProject,
    assignments: List<AiCastSlotAssignment>,
    rememberedColors: Map<String, Int>,
    reconcileColors: (List<Speaker>, List<DialogueEvent>, Map<String, Int>) -> Pair<List<Speaker>, Map<String, Int>> =
        { spks, _, mem -> spks to mem },
    summary: String = "",
    groundingQueries: List<String> = emptyList(),
    groundingSources: List<String> = emptyList(),
    discoveryTimestampMs: Long? = null,
): Pair<DialogueLensProject, Map<String, Int>> {
    val workingSpeakers = project.speakers.toMutableList()
    val newlyConfirmedSpeakerNames = mutableMapOf<String, String>()

    assignments.forEach { assignment ->
        val slotChar = assignment.slot.trim().uppercase().firstOrNull()
        val slotIdx = if (slotChar != null && slotChar in 'A'..'L') (slotChar - 'A') else -1
        if (slotIdx !in 0..11) return@forEach
        if (assignment.displayName.isBlank() && assignment.visualVoiceNotes.isBlank()) return@forEach

        while (workingSpeakers.size <= slotIdx) {
            val nextIdx = workingSpeakers.size
            val letter = ('A' + nextIdx)
            workingSpeakers.add(
                Speaker(
                    id = "spk_${letter.lowercaseChar()}",
                    defaultLabel = "Speaker $letter",
                    accentIndex = nextIdx % SpeakerColorOrder.PALETTE_SIZE,
                    firstAppearedMs = discoveryTimestampMs,
                    isIdentityConfirmed = false,
                )
            )
        }

        val existing = workingSpeakers[slotIdx]
        if (existing.isLocked) return@forEach

        val normalizedRaw = assignment.displayName.trim().replace(Regex("\\s+"), " ")
        val cleanedNewName = if (normalizedRaw.length <= 26) {
            normalizedRaw
        } else {
            val slice = normalizedRaw.take(26)
            val spaceIdx = slice.lastIndexOf(' ')
            if (spaceIdx >= 8) slice.substring(0, spaceIdx).trimEnd(',', '-', ':', '/') else slice.trim()
        }
        val mergedNotes = buildString {
            val incomingNotes = assignment.visualVoiceNotes.trim()
            if (incomingNotes.isNotBlank()) {
                append(incomingNotes)
            } else if (!assignment.isVisuallyConfirmed &&
                cleanedNewName.isNotBlank() &&
                !cleanedNewName.matches(Regex("^Speaker\\s+[A-Z0-9]+$", RegexOption.IGNORE_CASE))
            ) {
                append(cleanedNewName)
            } else if (existing.visualVoiceNotes.isNotBlank()) {
                append(existing.visualVoiceNotes)
            }
        }
        val mergedReason = assignment.rationale.trim().ifBlank { existing.discoveryReason }
        val mergedFirstSeen = existing.firstAppearedMs ?: discoveryTimestampMs

        if (!assignment.isVisuallyConfirmed) {
            if (!existing.isConfirmedCharacter) {
                workingSpeakers[slotIdx] = existing.copy(
                    isIdentityConfirmed = false,
                    isRolePlaceholder = true,
                    firstAppearedMs = mergedFirstSeen,
                    visualVoiceNotes = mergedNotes.ifBlank { existing.visualVoiceNotes },
                    discoveryReason = mergedReason,
                )
            } else if (mergedNotes != existing.visualVoiceNotes ||
                mergedReason != existing.discoveryReason ||
                mergedFirstSeen != existing.firstAppearedMs
            ) {
                workingSpeakers[slotIdx] = existing.copy(
                    firstAppearedMs = mergedFirstSeen,
                    visualVoiceNotes = mergedNotes.ifBlank { existing.visualVoiceNotes },
                    discoveryReason = mergedReason,
                )
            }
            return@forEach
        }

        if (cleanedNewName.isBlank()) return@forEach

        val shouldApplyName = !existing.isConfirmedCharacter ||
            !existing.hasDistinctCharacterName ||
            (existing.isRolePlaceholder && !assignment.isRolePlaceholder)

        if (shouldApplyName && (!existing.displayName.equals(cleanedNewName, ignoreCase = true) || !existing.isIdentityConfirmed)) {
            val priorHistory = if (existing.hasDistinctCharacterName &&
                existing.displayName.isNotBlank() &&
                !existing.displayName.equals(cleanedNewName, ignoreCase = true)
            ) {
                (existing.previousNames + existing.displayName).distinct().takeLast(4)
            } else {
                existing.previousNames
            }
            workingSpeakers[slotIdx] = existing.copy(
                customName = cleanedNewName,
                isRolePlaceholder = assignment.isRolePlaceholder,
                isIdentityConfirmed = true,
                firstAppearedMs = mergedFirstSeen,
                visualVoiceNotes = mergedNotes.ifBlank { existing.visualVoiceNotes },
                previousNames = priorHistory,
                discoveryReason = mergedReason,
            )
            newlyConfirmedSpeakerNames[existing.id] = cleanedNewName
        } else if (mergedNotes != existing.visualVoiceNotes ||
            mergedReason != existing.discoveryReason ||
            mergedFirstSeen != existing.firstAppearedMs
        ) {
            workingSpeakers[slotIdx] = existing.copy(
                firstAppearedMs = mergedFirstSeen,
                visualVoiceNotes = mergedNotes.ifBlank { existing.visualVoiceNotes },
                discoveryReason = mergedReason,
            )
        }
    }

    val retroactivelyUpdatedEvents = if (newlyConfirmedSpeakerNames.isEmpty()) {
        project.dialogueEvents
    } else {
        project.dialogueEvents.map { evt ->
            val confirmedName = evt.speakerId?.let { newlyConfirmedSpeakerNames[it] }
            if (confirmedName != null && !evt.lockedByUser) {
                val upgradedPlacement = when {
                    evt.dialogueType != DialogueType.SPOKEN -> PlacementMode.EDGE_DOCKED
                    evt.anchorPosition != null || evt.faceTrackId != null -> PlacementMode.AUTO
                    else -> evt.placementMode
                }
                val nextSummary = if (evt.attributionSummary.contains(confirmedName, ignoreCase = true)) {
                    evt.attributionSummary
                } else {
                    "Confirmed: $confirmedName"
                }
                evt.copy(
                    speakerConfidence = maxOf(evt.speakerConfidence, 0.90f),
                    placementMode = upgradedPlacement,
                    attributionSummary = nextSummary,
                )
            } else {
                evt
            }
        }
    }

    val (reconciledSpeakers, updatedMemory) = reconcileColors(
        workingSpeakers,
        retroactivelyUpdatedEvents,
        rememberedColors,
    )
    val mergedSummary = summary.ifBlank { project.castDiscoverySummary }
    val mergedQueries = (project.groundingQueries + groundingQueries).distinct()
    val mergedSources = (project.groundingSources + groundingSources).distinct().take(6)

    return project.copy(
        speakers = reconciledSpeakers,
        dialogueEvents = retroactivelyUpdatedEvents,
        castDiscoverySummary = mergedSummary,
        groundingQueries = mergedQueries,
        groundingSources = mergedSources,
    ) to updatedMemory
}

/**
 * Maps generic off-screen cutaway cues (OFF_SCREEN_BEHIND) onto a speaker's remembered left or right
 * studio edge whenever their preferredScreenSideX is established, and clears stale on-screen anchors
 * on off-screen cues so bubbles never attach a false pointer tail to a silent reaction shot.
 */
internal fun applyCutawayOffScreenSideMemory(
    events: List<DialogueEvent>,
    speakers: List<Speaker>,
    sceneBoundaryMs: List<Long> = emptyList(),
): List<DialogueEvent> {
    if (events.isEmpty()) return events
    val sortedBoundaries = sceneBoundaryMs.filter { it > 0L }.sorted()
    fun sceneKeyFor(event: DialogueEvent): String {
        val chapterBucket = sortedBoundaries.count { event.startTimeMs >= it }
        return "${event.shotId}:$chapterBucket"
    }

    val speakerById = speakers.associateBy { it.id }
    val spokenAvgSideBySceneAndSpeaker = events
        .filter { it.dialogueType == DialogueType.SPOKEN && it.speakerId != null && it.anchorPosition != null }
        .groupBy { sceneKeyFor(it) to it.speakerId!! }
        .mapValues { (_, list) -> list.mapNotNull { it.anchorPosition?.x }.average().toFloat() }
    val allowGlobalFallback = sortedBoundaries.isEmpty()

    return events.map { evt ->
        val isOffScreen = evt.dialogueType == DialogueType.OFF_SCREEN_LEFT ||
            evt.dialogueType == DialogueType.OFF_SCREEN_RIGHT ||
            evt.dialogueType == DialogueType.OFF_SCREEN_BEHIND
        if (!isOffScreen) return@map evt

        val resolvedType = if (evt.dialogueType == DialogueType.OFF_SCREEN_BEHIND && evt.speakerId != null) {
            val sceneSideX = spokenAvgSideBySceneAndSpeaker[sceneKeyFor(evt) to evt.speakerId]
            val sideX = sceneSideX ?: if (allowGlobalFallback) speakerById[evt.speakerId]?.preferredScreenSideX else null
            when {
                sideX != null && sideX < 0.45f -> DialogueType.OFF_SCREEN_LEFT
                sideX != null && sideX > 0.55f -> DialogueType.OFF_SCREEN_RIGHT
                else -> evt.dialogueType
            }
        } else {
            evt.dialogueType
        }
        val nextPlacement = if (evt.placementMode == PlacementMode.MANUAL_OVERRIDE) {
            evt.placementMode
        } else {
            PlacementMode.EDGE_DOCKED
        }
        if (resolvedType != evt.dialogueType || evt.anchorPosition != null || evt.placementMode != nextPlacement) {
            evt.copy(
                dialogueType = resolvedType,
                anchorPosition = if (nextPlacement == PlacementMode.MANUAL_OVERRIDE) evt.anchorPosition else null,
                placementMode = nextPlacement,
            )
        } else {
            evt
        }
    }
}

internal fun extractFirstHttpUrl(rawText: String): String? {
    val match = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""", RegexOption.IGNORE_CASE).find(rawText)
    return match?.value?.trimEnd('.', ',', ';', ')', ']')
}
