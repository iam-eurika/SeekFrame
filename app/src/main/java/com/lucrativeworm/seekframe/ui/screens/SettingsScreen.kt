package com.lucrativeworm.seekframe.ui.screens

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.runtime.snapshotFlow
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.lucrativeworm.seekframe.data.IndexBackups
import com.lucrativeworm.seekframe.ml.IndexKinds
import com.lucrativeworm.seekframe.ml.IndexSchedule
import com.lucrativeworm.seekframe.ml.ModelChoice
import com.lucrativeworm.seekframe.ml.ModelStore
import com.lucrativeworm.seekframe.ml.SpeechChoice
import com.lucrativeworm.seekframe.ml.SpeechEngine
import com.lucrativeworm.seekframe.ml.SpeechModel
import com.lucrativeworm.seekframe.ml.SpeechStatus
import com.lucrativeworm.seekframe.ml.SystemModelStatus
import com.lucrativeworm.seekframe.ml.BundledModel
import com.lucrativeworm.seekframe.ml.LiteModel
import com.lucrativeworm.seekframe.ui.components.Glyph
import com.lucrativeworm.seekframe.ui.components.GlyphIcon
import com.lucrativeworm.seekframe.ui.components.IconButton
import com.lucrativeworm.seekframe.ui.components.Txt
import com.lucrativeworm.seekframe.ui.components.lightLeak
import com.lucrativeworm.seekframe.ui.components.squish
import com.lucrativeworm.seekframe.ui.theme.Motion
import com.lucrativeworm.seekframe.ui.theme.Theme

class SettingsUiState(
    val choice: ModelChoice,
    val model: ModelStore.State,
    val system: SystemModelStatus,
    /** The [ModelStore.Source.id] search is running on right now, if any. */
    val activeModel: String?,
    val bundledDownloaded: Boolean,
    /** Sounds in videos searchable? null = not answered yet. */
    val sounds: Boolean? = null,
    /** Search runs on a model that should be replaced by the downloaded one (old model, or Android's with sounds on). */
    val fullModelMissing: Boolean = false,
    /** Progress of that background download, if one is running or failed. */
    val fullDownload: ModelStore.State? = null,
    /** The loaded model has an audio encoder. */
    val modelHears: Boolean = false,
    /** Speech-to-text for spoken words: the choice, what this phone offers, any download. */
    val speech: SpeechStatus = SpeechStatus(),
    /** This phone can run lite search (arm64), and whether its files are here. */
    val liteSupported: Boolean = false,
    val liteDownloaded: Boolean = false,
)

@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onBack: () -> Unit,
    onChoose: (ModelChoice) -> Unit,
    onDownload: () -> Unit,
    indexSchedule: IndexSchedule? = null,
    onIndexSchedule: (IndexSchedule) -> Unit = {},
    indexKinds: IndexKinds = IndexKinds(),
    onIndexKinds: (IndexKinds) -> Unit = {},
    onSounds: (Boolean) -> Unit = {},
    onDownloadFullModel: () -> Unit = {},
    onSpeech: (SpeechChoice) -> Unit = {},
    onDownloadSpeech: () -> Unit = {},
    backups: IndexBackups.State? = null,
    backupActions: BackupActions = BackupActions(),
    updates: UpdateSettings? = null,
) {
    val c = Theme.colors
    val t = Theme.type
    var open by rememberSaveable { mutableStateOf<Picker?>(null) }
    val close = { open = null }
    val systemOk = state.system != SystemModelStatus.UNSUPPORTED
    val liteOk = state.liteSupported || state.choice == ModelChoice.LITE
    // With only the downloaded model possible there's nothing to choose.
    val canChoose = systemOk || liteOk
    val downloadMb = BundledModel.APPROX_MB
    val liteMb = LiteModel.APPROX_MB

    // Where each section starts in the scrolled content, so the jump bar can scroll to it and
    // light up the one you're reading.
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val sections = remember(backups != null, updates != null) {
        Section.entries.filter { (it != Section.BACKUP || backups != null) && (it != Section.UPDATES || updates != null) }
    }
    val tops = remember { mutableStateMapOf<Section, Int>() }
    val nudge = with(density) { 12.dp.roundToPx() }
    val current by remember(sections) {
        derivedStateOf {
            if (scroll.maxValue > 0 && scroll.value >= scroll.maxValue - nudge) sections.last()
            else sections.lastOrNull { (tops[it] ?: Int.MAX_VALUE) <= scroll.value + nudge * 4 } ?: sections.first()
        }
    }
    val jump: (Section) -> Unit = { s -> tops[s]?.let { y -> scope.launch { scroll.animateScrollTo(y - nudge) } } }
    val track: (Section) -> Modifier = { s -> Modifier.onGloballyPositioned { tops[s] = it.positionInParent().y.toInt() } }

    // The chips scroll sideways on their own to keep the lit one in view, centred where possible.
    val chipScroll = rememberScrollState()
    val chipBounds = remember { mutableStateMapOf<Section, IntRange>() }
    LaunchedEffect(current) {
        val chip = snapshotFlow { chipBounds[current].takeIf { chipScroll.viewportSize > 0 } }.filterNotNull().first()
        chipScroll.animateScrollTo((chip.first + chip.last - chipScroll.viewportSize) / 2)
    }

    Box(Modifier.fillMaxSize().background(c.canvas)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            // Back, then one chip per section. Fixed, so every section is one tap away from anywhere.
            Row(Modifier.padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(Glyph.Back, "Back", onClick = onBack)
                Row(
                    Modifier.weight(1f).horizontalScroll(chipScroll).padding(end = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    sections.forEach { s ->
                        val bounds = Modifier.onGloballyPositioned {
                            val x = it.positionInParent().x.toInt()
                            chipBounds[s] = x..x + it.size.width
                        }
                        JumpChip(s, selected = s == current, modifier = bounds) { jump(s) }
                    }
                }
            }
            Column(Modifier.weight(1f).verticalScroll(scroll)) {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Txt("Settings", t.display)
                    Spacer(Modifier.height(24.dp))

                    // ── Search ──
                    Column(track(Section.SEARCH)) {
                        SectionHeader(
                            Section.SEARCH,
                            when {
                                state.choice == ModelChoice.LITE -> "Search, \"More like this\" and Circle run on lite search: a small model reads each picture into words, on this phone."
                                canChoose -> "Search, \"More like this\" and Circle all run on a model on this phone. Choose which."
                                else -> "Search, \"More like this\" and Circle all run on EmbeddingGemma 2, downloaded to this phone."
                            },
                        )
                        // Without AICore or lite there is only the downloaded model, so there's nothing to choose.
                        if (canChoose) {
                            Spacer(Modifier.height(16.dp))
                            SettingTile(
                                glyph = Glyph.Sparkle,
                                label = "Model",
                                value = when (state.choice) {
                                    ModelChoice.AUTO -> "Automatic"
                                    ModelChoice.SYSTEM -> "Android system model"
                                    ModelChoice.BUNDLED -> "Downloaded model"
                                    ModelChoice.LITE -> "Lite search"
                                },
                                status = when (state.choice) {
                                    ModelChoice.AUTO -> autoStatus(state)
                                    ModelChoice.SYSTEM -> systemStatus(state.system)
                                    ModelChoice.BUNDLED -> if (state.bundledDownloaded) "Downloaded" else "Not downloaded"
                                    ModelChoice.LITE -> if (state.liteDownloaded) "Downloaded, can't hear sounds" else "Not downloaded"
                                },
                                onClick = { open = Picker.MODEL },
                            )
                        }
                        AnimatedVisibility(
                            visible = state.model !is ModelStore.State.Ready,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut(tween(160)) + shrinkVertically(Motion.glide()),
                        ) {
                            NeedsAction(state.model, onDownload, Modifier.padding(top = 12.dp))
                        }
                        val full = state.fullDownload
                        AnimatedVisibility(
                            visible = state.model is ModelStore.State.Ready && (state.fullModelMissing || full != null),
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut(tween(160)) + shrinkVertically(Motion.glide()),
                        ) {
                            NeedsAction(
                                full ?: ModelStore.State.Missing(ModelStore.Target.BUNDLED),
                                onDownloadFullModel,
                                Modifier.padding(top = 12.dp),
                                missingText = "Search keeps working with the current model while the one that also hears downloads (about $downloadMb MB). Then your library is prepared again with it.",
                            )
                        }
                        if (systemOk) {
                            Spacer(Modifier.height(14.dp))
                            Txt(
                                "The two models make different kinds of fingerprints for your photos. After a switch, the library is re-indexed with the new one, so search fills back in over a few minutes.",
                                t.caption, c.inkFaint,
                            )
                        }
                    }

                    SectionBreak()

                    // ── Videos ──
                    Column(track(Section.VIDEOS)) {
                        SectionHeader(
                            Section.VIDEOS,
                            "Videos are always searchable by what they show. Sounds add what you hear, like a dog barking or the birthday song, and jump to that moment.",
                        )
                        Spacer(Modifier.height(16.dp))
                        SettingTile(
                            glyph = Glyph.Wave,
                            label = "Sounds",
                            value = when (state.sounds) {
                                true -> "Include sounds"
                                false -> "Pictures only"
                                null -> "Not chosen yet"
                            },
                            status = if (state.sounds == false) "Sounds aren't indexed" else soundStatus(state),
                            onClick = { open = Picker.SOUNDS },
                        )
                        AnimatedVisibility(
                            visible = state.sounds == true,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut(tween(160)) + shrinkVertically(Motion.glide()),
                        ) {
                            Column(Modifier.padding(top = 10.dp)) {
                                SettingTile(
                                    glyph = Glyph.Speech,
                                    label = "Spoken words",
                                    value = speechChoiceName(state.speech.choice),
                                    status = speechStatus(state.speech),
                                    onClick = { open = Picker.SPEECH },
                                )
                                val sp = state.speech
                                AnimatedVisibility(
                                    visible = sp.toFetch != null || sp.download != null,
                                    enter = fadeIn() + expandVertically(),
                                    exit = fadeOut(tween(160)) + shrinkVertically(Motion.glide()),
                                ) {
                                    NeedsAction(
                                        sp.download ?: ModelStore.State.Missing(
                                            if (sp.toFetch == SpeechEngine.ANDROID) ModelStore.Target.SYSTEM else ModelStore.Target.BUNDLED
                                        ),
                                        onDownloadSpeech,
                                        Modifier.padding(top = 12.dp),
                                        missingText = if (sp.toFetch == SpeechEngine.ANDROID) "Android will download its speech model for this phone. Nothing is fetched until you tap Download."
                                        else "The app's speech model is a one-time download of about ${SpeechModel.APPROX_MB} MB (English). Nothing is fetched until you tap Download.",
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        Txt(
                            "Spoken words writes down what people say, so you can search for the exact words. Switching any of these changes which model your library is prepared with, so search fills back in over a while.",
                            t.caption, c.inkFaint,
                        )
                    }

                    SectionBreak()

                    // ── Preparing ──
                    Column(track(Section.PREPARING)) {
                        SectionHeader(Section.PREPARING, "Making photos searchable runs on this phone and keeps it busy for a while.")
                        Spacer(Modifier.height(16.dp))
                        SettingTile(
                            glyph = Glyph.Moon,
                            label = "When",
                            value = when (indexSchedule) {
                                IndexSchedule.WHEN_IDLE -> "While I'm asleep"
                                IndexSchedule.ANYTIME -> "Anytime"
                                null -> "Not chosen yet"
                            },
                            status = when (indexSchedule) {
                                IndexSchedule.WHEN_IDLE -> "New photos become searchable by morning"
                                IndexSchedule.ANYTIME -> "Search fills in sooner"
                                null -> "Nothing is prepared until you choose"
                            },
                            onClick = { open = Picker.SCHEDULE },
                        )
                        Spacer(Modifier.height(10.dp))
                        SettingTile(
                            glyph = Glyph.Photo,
                            label = "What",
                            value = when {
                                indexKinds.photos && indexKinds.videos -> "Photos and videos"
                                indexKinds.photos -> "Photos only"
                                indexKinds.videos -> "Videos only"
                                else -> "Nothing for now"
                            },
                            status = when {
                                indexKinds.photos && indexKinds.videos -> "Everything is prepared"
                                indexKinds.photos -> "Videos wait until you tick them"
                                indexKinds.videos -> "Photos wait until you tick them"
                                else -> "Preparing is on hold"
                            },
                            onClick = { open = Picker.KINDS },
                        )
                    }

                    // ── Backup ──
                    if (backups != null) {
                        SectionBreak()
                        Column(track(Section.BACKUP)) {
                            BackupSection(backups, state.activeModel, backupActions)
                        }
                    }

                    // ── Updates ──
                    if (updates != null) {
                        SectionBreak()
                        Column(track(Section.UPDATES)) {
                            UpdatesSection(updates)
                        }
                    }
                    Spacer(Modifier.height(32.dp))
                }
            }
        }

        OptionSheet(open == Picker.MODEL && canChoose, "Search model", Glyph.Sparkle, onDismiss = close) {
            Option(
                title = "Automatic",
                body = "Android's built-in model when this phone has it, otherwise the downloaded one.",
                status = autoStatus(state),
                selected = state.choice == ModelChoice.AUTO,
                onClick = { onChoose(ModelChoice.AUTO); close() },
            )
            if (systemOk || state.choice == ModelChoice.SYSTEM) {
            Spacer(Modifier.height(10.dp))
            Option(
                title = "Android system model",
                body = "Provided by Android through ML Kit and AICore. Nothing extra for the app to download, and it uses the phone's AI chip where there is one.",
                status = systemStatus(state.system),
                selected = state.choice == ModelChoice.SYSTEM,
                enabled = systemOk || state.choice == ModelChoice.SYSTEM,
                onClick = { onChoose(ModelChoice.SYSTEM); close() },
            )
            }
            Spacer(Modifier.height(10.dp))
            Option(
                title = "Downloaded model",
                body = "Bundled with the app as a one-time download of about $downloadMb MB. Works on any phone.",
                status = if (state.bundledDownloaded) "Downloaded" else "Not downloaded",
                selected = state.choice == ModelChoice.BUNDLED,
                onClick = { onChoose(ModelChoice.BUNDLED); close() },
            )
            if (liteOk) {
                Spacer(Modifier.height(10.dp))
                Option(
                    title = "Lite search",
                    body = "About $liteMb MB, light enough for any phone. A small model reads each picture into words, text in photos included, and searches those in English, German, French, Spanish, Italian, Dutch or Polish. It can't hear sounds, and \"More like this\" matches what pictures show rather than how they look.",
                    status = if (state.liteDownloaded) "Downloaded" else "Not downloaded",
                    selected = state.choice == ModelChoice.LITE,
                    onClick = { onChoose(ModelChoice.LITE); close() },
                )
            }
        }

        OptionSheet(open == Picker.SOUNDS, "Sounds in videos", Glyph.Wave, onDismiss = close) {
            Option(
                title = "Include sounds",
                body = "Also search videos by what you hear. Uses the downloaded model (about $downloadMb MB), since Android's built-in one can't hear. Videos take longer to prepare.",
                status = soundStatus(state),
                selected = state.sounds == true,
                onClick = { onSounds(true); close() },
            )
            Spacer(Modifier.height(10.dp))
            Option(
                title = "Pictures only",
                body = "Search videos by what they show. Lighter and faster to prepare.",
                status = if (state.sounds == null) "Not chosen yet" else "Sounds aren't indexed",
                selected = state.sounds == false,
                onClick = { onSounds(false); close() },
            )
        }

        OptionSheet(open == Picker.SPEECH, "Spoken words", Glyph.Speech, onDismiss = close) {
            val sp = state.speech
            Option(
                title = "Automatic",
                body = "Android's speech model when this phone offers it, otherwise the app's own download.",
                status = if (sp.choice == SpeechChoice.AUTO) speechStatus(sp) else if (sp.androidOffered) "Would use Android's model" else "Would use the app's model",
                selected = sp.choice == SpeechChoice.AUTO,
                onClick = { onSpeech(SpeechChoice.AUTO); close() },
            )
            Spacer(Modifier.height(10.dp))
            Option(
                title = "Android's speech model",
                body = "Provided by Android through ML Kit, which downloads and updates it. More languages and better accuracy. Needs Android 12 or later on a supported phone.",
                status = androidSpeechStatus(sp.android),
                selected = sp.choice == SpeechChoice.ANDROID,
                enabled = sp.androidOffered || sp.choice == SpeechChoice.ANDROID,
                onClick = { onSpeech(SpeechChoice.ANDROID); close() },
            )
            Spacer(Modifier.height(10.dp))
            Option(
                title = "The app's own model",
                body = "A one-time download of about ${SpeechModel.APPROX_MB} MB that works on any phone. English only.",
                status = if (sp.downloaded) "Downloaded" else "Not downloaded",
                selected = sp.choice == SpeechChoice.DOWNLOADED,
                onClick = { onSpeech(SpeechChoice.DOWNLOADED); close() },
            )
            Spacer(Modifier.height(10.dp))
            Option(
                title = "Off",
                body = "Don't write down spoken words. Anything already written down is forgotten.",
                status = "Spoken words aren't searchable",
                selected = sp.choice == SpeechChoice.OFF,
                onClick = { onSpeech(SpeechChoice.OFF); close() },
            )
        }

        // Checkboxes: the sheet stays open while the user ticks, and closes on Done or a tap outside.
        OptionSheet(open == Picker.KINDS, "What to prepare", Glyph.Photo, onDismiss = close) {
            Txt(
                "Choose what gets made searchable. Unticking something keeps what's already done; it just waits until you tick it again.",
                t.caption, c.inkSoft,
            )
            Spacer(Modifier.height(14.dp))
            Option(
                title = "Photos",
                body = "Quick to prepare, a fraction of a second each.",
                status = if (indexKinds.photos) "Being prepared" else "On hold",
                selected = indexKinds.photos,
                role = Role.Checkbox,
                onClick = { onIndexKinds(indexKinds.copy(photos = !indexKinds.photos)) },
            )
            Spacer(Modifier.height(10.dp))
            Option(
                title = "Videos",
                body = "Much slower: every scene, and with sounds on, what's heard and said.",
                status = if (indexKinds.videos) "Being prepared" else "On hold",
                selected = indexKinds.videos,
                role = Role.Checkbox,
                onClick = { onIndexKinds(indexKinds.copy(videos = !indexKinds.videos)) },
            )
            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) { Pill("Done", close) }
        }

        OptionSheet(open == Picker.SCHEDULE, "When to prepare photos", Glyph.Moon, onDismiss = close) {
            Option(
                title = "While I'm asleep",
                body = "Only when the phone is charging and not in use, like overnight. Nothing slows down during the day.",
                status = "New photos become searchable by morning",
                selected = indexSchedule == IndexSchedule.WHEN_IDLE,
                onClick = { onIndexSchedule(IndexSchedule.WHEN_IDLE); close() },
            )
            Spacer(Modifier.height(10.dp))
            Option(
                title = "Anytime",
                body = "Starts right away and keeps going in the background, easing off while you use the phone.",
                status = "Search fills in sooner",
                selected = indexSchedule == IndexSchedule.ANYTIME,
                onClick = { onIndexSchedule(IndexSchedule.ANYTIME); close() },
            )
        }
    }
}

private enum class Picker { MODEL, SOUNDS, SPEECH, SCHEDULE, KINDS }

private fun speechChoiceName(c: SpeechChoice?): String = when (c) {
    SpeechChoice.AUTO -> "Automatic"
    SpeechChoice.ANDROID -> "Android's speech model"
    SpeechChoice.DOWNLOADED -> "The app's own model"
    SpeechChoice.OFF -> "Off"
    null -> "Not chosen yet"
}

private fun speechStatus(s: SpeechStatus): String = when {
    s.choice == null -> "Nothing is downloaded until you choose"
    s.choice == SpeechChoice.OFF -> "Spoken words aren't searchable"
    s.download is ModelStore.State.Downloading -> "Downloading…"
    s.engine == SpeechEngine.ANDROID -> "On, using Android's speech model"
    s.engine == SpeechEngine.DOWNLOADED -> "On, using the app's model"
    s.choice == SpeechChoice.ANDROID && !s.androidOffered -> "Not available on this phone. Choose another option"
    else -> "Needs a download"
}

private fun androidSpeechStatus(s: SystemModelStatus): String = when (s) {
    SystemModelStatus.CHECKING -> "Checking this phone…"
    SystemModelStatus.AVAILABLE -> "Ready on this phone"
    SystemModelStatus.DOWNLOADABLE -> "Available, Android needs to download it"
    SystemModelStatus.DOWNLOADING -> "Android is downloading it"
    else -> "Not available on this phone"
}

/** The page's sections, in order. Each has one icon, used on its jump chip, header and nowhere else. */
private enum class Section(val title: String, val glyph: Glyph) {
    SEARCH("Search", Glyph.Search),
    VIDEOS("Videos", Glyph.Play),
    PREPARING("Preparing", Glyph.Clock),
    BACKUP("Backup", Glyph.Folder),
    UPDATES("Updates", Glyph.Sparkle),
}

/** A glyph on a soft rounded square, so icons read as markers rather than buttons. */
@Composable
private fun IconBadge(glyph: Glyph, tint: Color, fill: Color, size: Dp = 36.dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.33f)).background(fill),
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(glyph, tint, size = size * 0.55f) }
}

@Composable
private fun SectionHeader(section: Section, blurb: String) {
    val c = Theme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconBadge(section.glyph, c.safelight, c.safelightSoft)
        Spacer(Modifier.width(12.dp))
        Txt(section.title, Theme.type.title)
    }
    Spacer(Modifier.height(10.dp))
    Txt(blurb, Theme.type.caption, c.inkSoft)
}

/** A hairline with room around it, so sections read as separate blocks. */
@Composable
private fun SectionBreak() {
    Spacer(Modifier.height(28.dp))
    Box(Modifier.fillMaxWidth().height(1.dp).background(Theme.colors.line))
    Spacer(Modifier.height(28.dp))
}

/** Top-bar shortcut to a section; filled while that section is on screen. */
@Composable
private fun JumpChip(section: Section, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Theme.colors
    val fill by animateColorAsState(if (selected) c.safelightSoft else c.raised, tween(200), label = "chip")
    val ink by animateColorAsState(if (selected) c.safelight else c.inkSoft, tween(200), label = "chipInk")
    Row(
        modifier
            .squish(pressedScale = 0.92f, onClick = onClick)
            .semantics { role = Role.Tab; this.selected = selected }
            .clip(RoundedCornerShape(50))
            .background(fill)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphIcon(section.glyph, ink, size = 16.dp)
        Spacer(Modifier.width(6.dp))
        Txt(section.title, Theme.type.label, ink)
    }
}

/** A setting with several choices: shows the current one, and opens a sheet to change it. */
@Composable
private fun SettingTile(glyph: Glyph, label: String, value: String, status: String, onClick: () -> Unit) {
    val c = Theme.colors
    val t = Theme.type
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .squish(pressedScale = 0.97f, onClick = onClick)
            .semantics { role = Role.Button }
            .clip(shape)
            .background(c.raised)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBadge(glyph, c.ink, c.sunken, size = 40.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Txt(label, t.caption, c.inkFaint)
            Spacer(Modifier.height(2.dp))
            Txt(value, t.label)
            Spacer(Modifier.height(4.dp))
            Txt(status, t.caption, c.inkSoft)
        }
        Spacer(Modifier.width(12.dp))
        GlyphIcon(Glyph.Forward, c.inkFaint, size = 20.dp)
    }
}

/** Bottom sheet listing a setting's choices. Picking one applies it and closes the sheet. */
@Composable
private fun OptionSheet(
    visible: Boolean,
    title: String,
    glyph: Glyph,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val c = Theme.colors
    BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(tween(200)), exit = fadeOut(tween(160))) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f))
                    .pointerInput(Unit) { detectTapGestures { onDismiss() } },
            )
        }
        AnimatedVisibility(
            visible,
            enter = slideInVertically(Motion.glide()) { it },
            exit = slideOutVertically(tween(180)) { it },
            modifier = Modifier.align(Alignment.BottomCenter).statusBarsPadding().padding(top = 48.dp),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                    .background(c.raised)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 22.dp, vertical = 12.dp),
            ) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape).background(c.line),
                )
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(glyph, c.safelight, c.safelightSoft)
                    Spacer(Modifier.width(12.dp))
                    Txt(title, Theme.type.title, c.ink)
                }
                Spacer(Modifier.height(16.dp))
                content()
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

private fun autoStatus(s: SettingsUiState): String = when {
    s.choice != ModelChoice.AUTO -> when (s.system) {
        SystemModelStatus.AVAILABLE -> "Would use Android's model"
        SystemModelStatus.CHECKING -> "Checking this phone…"
        else -> "Would use the downloaded model"
    }
    s.activeModel == null -> if (s.model is ModelStore.State.Ready) "Loading the model…" else "Not set up yet"
    s.activeModel.startsWith("mlkit:") -> "Using Android's model"
    s.activeModel == LiteModel.ID -> "Using lite search"
    else -> "Using the downloaded model"
}

private fun soundStatus(s: SettingsUiState): String = when {
    s.sounds != true -> if (s.sounds == null) "Not chosen yet" else "Off"
    s.choice == ModelChoice.SYSTEM -> "Android's model can't hear. Choose Automatic or the downloaded model above"
    s.choice == ModelChoice.LITE -> "Lite search can't hear. Choose Automatic or the downloaded model above"
    s.modelHears -> "On, sounds are being indexed"
    s.fullDownload is ModelStore.State.Downloading -> "Downloading the model that can hear…"
    s.fullModelMissing -> "Needs the model that can hear"
    else -> "On"
}

private fun systemStatus(s: SystemModelStatus): String = when (s) {
    SystemModelStatus.CHECKING -> "Checking this phone…"
    SystemModelStatus.UNREACHABLE -> "Android's model service didn't respond"
    SystemModelStatus.UNSUPPORTED -> "Not available on this phone"
    SystemModelStatus.DOWNLOADABLE -> "Available, Android needs to download it"
    SystemModelStatus.DOWNLOADING -> "Android is downloading it"
    SystemModelStatus.AVAILABLE -> "Ready on this phone"
}

/** A track with a sliding thumb; [on] runs 0..1 so it animates with the row's spring. */
@Composable
private fun ToggleSwitch(on: Float) {
    val c = Theme.colors
    val track = androidx.compose.ui.graphics.lerp(c.inkFaint.copy(alpha = 0.35f), c.safelight, on)
    val thumb = androidx.compose.ui.graphics.lerp(c.raised, c.onSafelight, on)
    Box(
        Modifier.width(48.dp).height(28.dp).clip(CircleShape).background(track).padding(4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier.padding(start = 20.dp * on.coerceIn(0f, 1f)).size(20.dp).clip(CircleShape).background(thumb),
        )
    }
}

@Composable
private fun Option(
    title: String,
    body: String,
    status: String,
    selected: Boolean,
    enabled: Boolean = true,
    role: Role = Role.RadioButton,
    onClick: () -> Unit,
) {
    val c = Theme.colors
    val t = Theme.type
    // No outline: the fill alone sets the card apart. Unselected cards sit on the sheet's own
    // colour, so they take a faint ink wash instead.
    val isSwitch = role == Role.Switch
    // A switch says on/off by itself, so its card stays neutral instead of lighting up.
    val fill by animateColorAsState(if (selected && !isSwitch) c.safelightSoft else c.line, tween(200), label = "fill")
    val dot by animateFloatAsState(if (selected) 1f else 0f, Motion.settle(), label = "dot")
    if (isSwitch) {
        Row(
            Modifier
                .fillMaxWidth()
                .alpha(if (enabled) 1f else 0.45f)
                .then(if (enabled) Modifier.squish(pressedScale = 0.97f, onClick = onClick) else Modifier)
                .semantics { this.role = role; this.selected = selected }
                .clip(RoundedCornerShape(18.dp))
                .background(fill)
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Txt(title, t.label)
                Spacer(Modifier.height(4.dp))
                Txt(body, t.caption, c.inkSoft)
            }
            Spacer(Modifier.width(14.dp))
            ToggleSwitch(dot)
        }
        return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .then(if (enabled) Modifier.squish(pressedScale = 0.97f, onClick = onClick) else Modifier)
            .semantics { this.role = role; this.selected = selected }
            .clip(RoundedCornerShape(18.dp))
            .background(fill)
            .padding(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (role == Role.Checkbox) {
            // A ticked box on the left, for choices that can be combined.
            val box = RoundedCornerShape(6.dp)
            val tick = c.raised
            Box(
                Modifier.padding(top = 2.dp).size(20.dp).clip(box)
                    .background(c.safelight.copy(alpha = dot))
                    .border(1.75.dp, if (selected) c.safelight else c.inkFaint, box)
                    .drawBehind {
                        if (dot > 0f) {
                            val w = size.width
                            val path = androidx.compose.ui.graphics.Path().apply {
                                moveTo(w * 0.24f, w * 0.52f)
                                lineTo(w * 0.43f, w * 0.70f)
                                lineTo(w * 0.77f, w * 0.32f)
                            }
                            drawPath(
                                path, tick.copy(alpha = dot),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(
                                    width = 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                    join = androidx.compose.ui.graphics.StrokeJoin.Round,
                                ),
                            )
                        }
                    },
            )
        } else {
            Box(
                Modifier.padding(top = 2.dp).size(20.dp).clip(CircleShape)
                    .border(1.75.dp, if (selected) c.safelight else c.inkFaint, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(10.dp * dot).clip(CircleShape).background(c.safelight))
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Txt(title, t.label)
            Spacer(Modifier.height(4.dp))
            Txt(body, t.caption, c.inkSoft)
            Spacer(Modifier.height(8.dp))
            Txt(status, t.caption, if (selected) c.safelight else c.inkFaint)
        }
    }
}

/** What the chosen model still needs: a download, or a different choice on this phone. */
@Composable
private fun NeedsAction(
    model: ModelStore.State,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
    missingText: String? = null,
) {
    val c = Theme.colors
    val t = Theme.type
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.raised).padding(16.dp)) {
        when (model) {
            is ModelStore.State.Missing -> {
                Txt(
                    missingText ?: when (model.target) {
                        ModelStore.Target.SYSTEM -> "Android will download the model for this phone."
                        ModelStore.Target.LITE -> "Lite search needs a one-time download of about ${LiteModel.APPROX_MB} MB."
                        ModelStore.Target.BUNDLED -> "The model needs a one-time download."
                    },
                    t.caption, c.inkSoft,
                )
                Spacer(Modifier.height(12.dp))
                Pill("Download", onDownload)
            }
            is ModelStore.State.Downloading -> {
                val p by animateFloatAsState(model.fraction, Motion.gentle(), label = "dl")
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(c.sunken)) {
                    Box(Modifier.fillMaxWidth(p).height(6.dp).clip(CircleShape).background(c.safelight))
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Txt("Downloading", t.caption, c.inkSoft)
                    if (model.total > 0) Txt("${model.bytes / 1_000_000} / ${model.total / 1_000_000} MB", t.numeric, c.inkFaint)
                }
            }
            ModelStore.State.Verifying -> {
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).lightLeak(c.sunken, c.safelight.copy(alpha = 0.6f)))
                Spacer(Modifier.height(8.dp))
                Txt("Checking the download…", t.caption, c.inkSoft)
            }
            ModelStore.State.Unsupported -> Txt(
                "This phone's Android doesn't offer the model. Search is off until you choose Automatic or the downloaded model.",
                t.caption, c.safelight,
            )
            is ModelStore.State.Failed -> {
                Txt(model.message, t.caption, c.safelight)
                Spacer(Modifier.height(12.dp))
                Pill("Try again", onDownload)
            }
            is ModelStore.State.Ready -> Unit
        }
    }
}

@Composable
private fun Pill(text: String, onClick: () -> Unit) {
    val c = Theme.colors
    Box(
        Modifier.squish(onClick = onClick).clip(RoundedCornerShape(50)).background(c.safelight)
            .padding(horizontal = 18.dp, vertical = 10.dp),
    ) { Txt(text, Theme.type.label, c.onSafelight) }
}

class BackupActions(
    val onPickFolder: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onBackupNow: () -> Unit = {},
    val onRestore: (IndexBackups.BackupFile) -> Unit = {},
    val onAuto: (Boolean) -> Unit = {},
    val onDismissMessage: () -> Unit = {},
)

/** What Settings shows about app updates, and what it can do about them. */
class UpdateSettings(
    val installed: String,
    val enabled: Boolean,
    /** Result of the last "Check now", if any. */
    val status: String?,
    val onEnabled: (Boolean) -> Unit,
    val onCheckNow: () -> Unit,
)

/** The installed version, a daily check that can be turned off, and a check on demand. */
@Composable
private fun UpdatesSection(updates: UpdateSettings) {
    val c = Theme.colors
    val t = Theme.type
    SectionHeader(
        Section.UPDATES,
        "New versions are published on GitHub. Checking asks GitHub which version is newest; nothing about you or your photos is sent.",
    )
    Spacer(Modifier.height(16.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.raised).padding(16.dp)) {
        Txt("Version ${updates.installed}", t.label)
        Spacer(Modifier.height(4.dp))
        Txt(updates.status ?: "Tap below to look for a newer version now.", t.caption, c.inkFaint)
        Spacer(Modifier.height(12.dp))
        Pill("Check now", updates.onCheckNow)
    }
    Spacer(Modifier.height(10.dp))
    Option(
        title = "Check for updates",
        body = "Once a day when you open the app. When there's a new version you can download it or ignore it.",
        status = if (updates.enabled) "On" else "Off",
        selected = updates.enabled,
        role = Role.Switch,
        onClick = { updates.onEnabled(!updates.enabled) },
    )
}

/** Pick a folder once; back up there by hand or automatically; restore by tapping a backup. */
@Composable
private fun BackupSection(state: IndexBackups.State, activeModel: String?, actions: BackupActions) {
    val c = Theme.colors
    val t = Theme.type
    LaunchedEffect(Unit) { actions.onRefresh() }
    SectionHeader(
        Section.BACKUP,
        "Save what search knows about your photos to a folder, so after a reinstall or on a new phone you restore it instead of preparing everything again.",
    )
    Spacer(Modifier.height(16.dp))

    val busy = state.work != null
    if (state.folderName == null || state.lostAccess) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.raised).padding(16.dp)) {
            Txt(
                if (state.lostAccess) "The app can no longer reach \"${state.folderName}\". Choose it again to see your backups."
                else "Choose a folder, such as Documents/SeekFrame. After a reinstall, choose the same folder and your backups appear here.",
                t.caption, c.inkSoft,
            )
            Spacer(Modifier.height(12.dp))
            Pill("Choose folder", actions.onPickFolder)
        }
        Message(state, actions)
        return
    }

    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.raised).padding(16.dp)) {
        Txt(state.folderName, t.label)
        Spacer(Modifier.height(4.dp))
        Txt(
            if (state.lastBackupAt > 0) "Last backup ${formatDate(state.lastBackupAt)}" else "No backup from this phone yet",
            t.caption, c.inkFaint,
        )
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.alpha(if (busy) 0.45f else 1f)) { Pill("Back up now") { if (!busy) actions.onBackupNow() } }
            Spacer(Modifier.width(16.dp))
            Box(Modifier.squish(onClick = actions.onPickFolder).padding(vertical = 10.dp)) {
                Txt("Change folder", t.label, c.safelight)
            }
        }
        if (busy) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).lightLeak(c.sunken, c.safelight.copy(alpha = 0.6f)))
            Spacer(Modifier.height(8.dp))
            Txt(
                when (state.work) {
                    IndexBackups.Work.BACKING_UP -> "Backing up…"
                    IndexBackups.Work.RESTORING -> "Restoring… indexing is paused until this finishes"
                    else -> "Looking for backups…"
                },
                t.caption, c.inkSoft,
            )
        }
    }
    Message(state, actions)
    Spacer(Modifier.height(10.dp))
    Option(
        title = "Back up automatically",
        body = "After photos are prepared, a fresh backup is saved here. The newest 5 are kept.",
        status = if (state.auto) "On" else "Off",
        selected = state.auto,
        role = Role.Switch,
        onClick = { actions.onAuto(!state.auto) },
    )

    if (state.files.isNotEmpty()) {
        Spacer(Modifier.height(22.dp))
        Txt("Restore", t.label)
        Spacer(Modifier.height(4.dp))
        Txt(
            "Gives photos on this phone their search data back. Anything a backup doesn't cover is prepared as usual.",
            t.caption, c.inkSoft,
        )
        Spacer(Modifier.height(12.dp))
        state.files.forEach { file ->
            BackupRow(file, activeModel, enabled = !busy, onRestore = { actions.onRestore(file) })
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun Message(state: IndexBackups.State, actions: BackupActions) {
    val message = state.message ?: return
    Spacer(Modifier.height(10.dp))
    Box(Modifier.fillMaxWidth().squish(pressedScale = 0.98f, onClick = actions.onDismissMessage)) {
        Txt(message, Theme.type.caption, Theme.colors.safelight)
    }
}

@Composable
private fun BackupRow(file: IndexBackups.BackupFile, activeModel: String?, enabled: Boolean, onRestore: () -> Unit) {
    val c = Theme.colors
    val t = Theme.type
    val h = file.header
    val otherModel = activeModel != null && h.models.isNotEmpty() && activeModel !in h.models
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.raised)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Txt(formatDate(h.createdAt), t.label)
            Spacer(Modifier.height(4.dp))
            Txt("${IndexBackups.count(h)} · ${"%.1f".format(file.bytes / 1_000_000.0)} MB", t.caption, c.inkSoft)
            Spacer(Modifier.height(4.dp))
            Txt(
                when {
                    otherModel -> "Made with ${modelName(h.models)}, not the model search uses now"
                    else -> "Made with ${modelName(h.models)}"
                },
                t.caption, if (otherModel) c.safelight else c.inkFaint,
            )
        }
        Spacer(Modifier.width(12.dp))
        Box(Modifier.alpha(if (enabled && !otherModel) 1f else 0.45f)) {
            Pill("Restore") { if (enabled && !otherModel) onRestore() }
        }
    }
}

private fun modelName(models: List<String>): String = when {
    models.isEmpty() -> "no model"
    models.size > 1 -> "more than one model"
    models[0].startsWith("mlkit:") -> "Android's model"
    else -> "the downloaded model"
}

private fun formatDate(ms: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(ms))
