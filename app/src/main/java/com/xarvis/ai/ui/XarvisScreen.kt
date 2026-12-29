package com.xarvis.ai.ui

import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.Manifest
import android.provider.Settings
import com.xarvis.ai.service.WakeWord
import com.xarvis.ai.tools.PermissionGate
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xarvis.ai.tools.ScreenshotFinder
import androidx.compose.ui.res.painterResource
import com.xarvis.ai.R
import com.xarvis.ai.files.DocumentReader
import com.xarvis.ai.files.SavedFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloat
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.xarvis.ai.device.Capability
import com.xarvis.ai.llm.LlmStatus
import com.xarvis.ai.llm.ModelDownload
import com.xarvis.ai.ui.theme.XarvisCyan
import com.xarvis.ai.ui.theme.XarvisMuted
import com.xarvis.ai.ui.theme.XarvisPurple
import com.xarvis.ai.ChatMessage
import com.xarvis.ai.viewmodel.XarvisViewModel

@Composable
fun XarvisScreen(viewModel: XarvisViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var input by rememberSaveable { mutableStateOf("") }
    var photo by rememberSaveable { mutableStateOf<Uri?>(null) }
    var document by rememberSaveable { mutableStateOf<Uri?>(null) }
    // Auto screenshot paste: when Rex comes back to XARVIS just after taking a screenshot, offer it.
    var recentShot by remember { mutableStateOf<Uri?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) { runCatching { PermissionGate.request(android.Manifest.permission.READ_MEDIA_IMAGES) } }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                PermissionGate.has(context, android.Manifest.permission.READ_MEDIA_IMAGES)
            ) {
                val s = ScreenshotFinder.recent(context)
                if (s != null && s != photo) recentShot = s
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    // Android's photo picker: no storage permission needed, Rex picks one photo.
    // "Take a photo": the phone's camera app shoots straight into Pictures/XARVIS, and the photo
    // comes back as an attachment to ask about (no camera permission needed).
    var shot by rememberSaveable { mutableStateOf<Uri?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = shot
        shot = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            com.xarvis.ai.files.CameraShots.finish(context, uri)
            photo = uri
            android.widget.Toast.makeText(context, "Photo saved in Gallery (Pictures/XARVIS). Ask me about it, or tap SEND.", android.widget.Toast.LENGTH_LONG).show()
        } else {
            com.xarvis.ai.files.CameraShots.discard(context, uri)
        }
    }
    // The S22 build declares the camera permission (for XARVIS Eyes). Once an app declares it, Android
    // refuses its "take a photo" camera shortcut until the permission is granted, so ask first.
    var cameraAfterPermission by remember { mutableStateOf<Boolean?>(null) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val selfie = cameraAfterPermission
        cameraAfterPermission = null
        if (granted && selfie != null) openCameraNow(context, selfie, { shot = it }, takePhoto)
        else if (!granted) android.widget.Toast.makeText(context, "Taking a photo needs the camera permission.", android.widget.Toast.LENGTH_LONG).show()
    }
    fun openCamera(selfie: Boolean) {
        val declared = runCatching {
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions.orEmpty().contains(Manifest.permission.CAMERA)
        }.getOrDefault(false)
        if (declared && !PermissionGate.has(context, Manifest.permission.CAMERA)) {
            cameraAfterPermission = selfie
            askCamera.launch(Manifest.permission.CAMERA)
            return
        }
        openCameraNow(context, selfie, { shot = it }, takePhoto)
    }
    LaunchedEffect(state.camera) {
        state.camera?.let { request ->
            viewModel.cameraOpened()
            openCamera(request.selfie)
        }
    }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            photo = uri
            document = null
        }
    }
    // Android's file picker: Rex picks any file (PDF, Word, Excel, text...); no storage permission needed.
    val pickDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            document = uri
            photo = null
        }
    }
    // The mic: Android's speech recognizer listens, and XARVIS answers aloud.
    var listening by remember { mutableStateOf(false) }
    // The "Say Xarvis" switch needs the microphone permission first.
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) WakeWord.setEnabled(context, true)
        else android.widget.Toast.makeText(context, "\"Xarvis\" needs the microphone permission.", android.widget.Toast.LENGTH_LONG).show()
    }
    // Whether this XARVIS listens for "Xarvis" itself (S22) or the XARVIS Ears app does (benco).
    val wakeHere = remember { WakeWord.available(context) }
    // "Load my voice": the voice zip made by the training page.
    val pickVoice = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.loadOwnVoice(uri) { msg ->
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    val listen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        listening = false
        WakeWord.paused = false
        val heard = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!heard.isNullOrBlank()) {
            viewModel.submit(heard, photo, document, spoken = true)
            photo = null
            document = null
        }
    }
    fun startListening() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to XARVIS")
        try {
            WakeWord.paused = true // the recognizer gets the mic
            listen.launch(intent)
            listening = true
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "This phone has no speech recognizer (install the Google app).", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    val documentName = remember(document) { document?.let { DocumentReader.displayName(context, it) } }
    var showAttach by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    // Left (☰): settings. Right (💬 or a swipe from the right edge): chats.
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val chatsDrawer = rememberDrawerState(DrawerValue.Closed)
    // The keyboard would cover half of the menu (26 Dec 2026).
    val typing = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(drawer.targetValue, chatsDrawer.targetValue) {
        if (drawer.targetValue == DrawerValue.Open || chatsDrawer.targetValue == DrawerValue.Open) typing.clearFocus()
    }
    val drawerScope = rememberCoroutineScope()
    LaunchedEffect(chatsDrawer.isOpen) { if (chatsDrawer.isOpen) viewModel.loadChats() }

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) listState.animateScrollToItem(state.messages.lastIndex)
    }

    fun send() {
        typing.clearFocus() // the keyboard would cover the answer (26 Dec 2026)
        viewModel.submit(input, photo, document)
        input = ""
        photo = null
        document = null
    }

    // Compose's drawer only opens from the start side, so the chats drawer is laid out right-to-left
    // (it then slides in from the right) and everything inside it is switched back to left-to-right.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
    ModalNavigationDrawer(
        drawerState = chatsDrawer,
        // Swiping opens chats; the settings menu opens with ☰ (two swipe drawers would fight over the gesture).
        gesturesEnabled = !drawer.isOpen,
        drawerContent = {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                ChatSessions(state.chats, state.chatId, enabled = !state.isProcessing) { id ->
                    viewModel.openChat(id)
                    drawerScope.launch { chatsDrawer.close() }
                }
            }
        },
    ) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = drawer.isOpen,
        drawerContent = {
            SettingsMenu(
                enabled = !state.isProcessing,
                wakeWord = state.wakeWord,
                onWakeWord = { on ->
                    if (!on) WakeWord.setEnabled(context, false)
                    else if (!WakeWord.available(context)) android.widget.Toast.makeText(
                        context, "On this phone the XARVIS Ears app listens for \"Xarvis\".", android.widget.Toast.LENGTH_LONG,
                    ).show()
                    else if (PermissionGate.has(context, Manifest.permission.RECORD_AUDIO)) WakeWord.setEnabled(context, true)
                    else askMic.launch(Manifest.permission.RECORD_AUDIO)
                },
                wakeHere = wakeHere,
                wakeNote = when {
                    wakeHere -> ""
                    !com.xarvis.ai.ears.EarsLink.installed(context) ->
                        "On this phone the small XARVIS Ears app listens for \"Xarvis\" (screen on or off). Tap to get it in XARVIS Updater."
                    com.xarvis.ai.ears.EarsLink.connected -> "XARVIS Ears is listening: say \"Xarvis\", wait for \"Yes, sir?\", then talk. Tap for practice and settings."
                    else -> "XARVIS Ears is on this phone but not listening. Tap to open it and switch it on."
                },
                onWakeScreen = {
                    if (wakeHere) WakeWord.openScreen(context)
                    else if (!com.xarvis.ai.ears.EarsLink.open(context)) {
                        android.widget.Toast.makeText(context, "Install XARVIS Ears from the list in XARVIS Updater.", android.widget.Toast.LENGTH_LONG).show()
                        com.xarvis.ai.update.Updates.openUpdater(context)
                    }
                },
                onAssistantSettings = { openAssistantSettings(context) },
                onRecordVoice = {
                    try {
                        context.startActivity(Intent(context, com.xarvis.ai.RecordVoiceActivity::class.java))
                    } catch (e: android.content.ActivityNotFoundException) {
                        // The benco build leaves it out.
                        android.widget.Toast.makeText(context, "Record your voice on the S22's XARVIS.", android.widget.Toast.LENGTH_LONG).show()
                    }
                },
                onLoadVoice = { pickVoice.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
                ownVoices = viewModel::ownVoices,
                ownVoiceOn = viewModel::ownVoiceOn,
                onOwnVoice = viewModel::setOwnVoice,
                onPermissions = { context.startActivity(Intent(context, com.xarvis.ai.PolicyActivity::class.java)) },
                onFolders = { context.startActivity(Intent(context, com.xarvis.ai.FoldersActivity::class.java)) },
                onXarvisCode = { context.startActivity(Intent(context, com.xarvis.ai.XarvisCodeActivity::class.java)) },
                onGameMod = { context.startActivity(Intent(context, com.xarvis.ai.GameModActivity::class.java)) },
                onHelp = { context.startActivity(Intent(context, com.xarvis.ai.HelpActivity::class.java)) },
                onBriefing = { context.startActivity(Intent(context, com.xarvis.ai.BriefingActivity::class.java)) },
                onEyes = {
                    // Built in on the S22 build; the benco has no camera (or uses the separate Eyes app).
                    val builtIn = Intent().setClassName(context, com.xarvis.ai.workflow.EYES_SCREEN)
                    val external = context.packageManager.getLaunchIntentForPackage("com.xarvis.eyes")
                    when {
                        com.xarvis.ai.workflow.hasScreen(context, com.xarvis.ai.workflow.EYES_SCREEN) -> context.startActivity(builtIn)
                        external != null -> context.startActivity(external)
                        else -> android.widget.Toast.makeText(context, "XARVIS Eyes isn't on this phone (it needs a camera).", android.widget.Toast.LENGTH_LONG).show()
                    }
                },
                onHands = { context.startActivity(Intent(context, com.xarvis.ai.HandsActivity::class.java)) },
                onRemote = { context.startActivity(Intent(context, com.xarvis.ai.RemoteScreenActivity::class.java)) },
                onGuardRemote = { context.startActivity(Intent(context, com.xarvis.ai.GuardRemoteActivity::class.java)) },
                onJobHunter = { context.startActivity(Intent(context, com.xarvis.ai.JobHunterActivity::class.java)) },
                onRelay = { context.startActivity(Intent(context, com.xarvis.ai.RelayActivity::class.java)) },
                onHelper = { context.startActivity(Intent(context, com.xarvis.ai.HelperLinkActivity::class.java)) },
                onTask = { context.startActivity(Intent(context, com.xarvis.ai.TaskActivity::class.java)) },
                onMemory = { context.startActivity(Intent(context, com.xarvis.ai.MemoryActivity::class.java)) },
                onAware = { context.startActivity(Intent(context, com.xarvis.ai.aware.BoardActivity::class.java)) },
                onActivityLog = {
                    context.startActivity(Intent(context, com.xarvis.ai.PolicyActivity::class.java).putExtra(com.xarvis.ai.PolicyActivity.EXTRA_LOG, true))
                },
                smartBrain = state.smartBrain, smartDownload = state.smartDownload,
                hasModel = state.llmStatus != LlmStatus.NotInstalled,
                onSmartBrain = viewModel::setSmartBrain,
                modelDownload = state.modelDownload, onDownloadModel = viewModel::downloadModel,
                cloudEnabled = state.cloudEnabled, hasCloudKey = viewModel::cloudHasKey,
                onCloud = viewModel::setCloud, onSaveKey = viewModel::saveCloudKey, onClearKey = viewModel::clearCloudKey,
                councilEnabled = state.councilEnabled, onCouncil = viewModel::setCouncil,
                cloudMemory = state.cloudMemory, onCloudMemory = viewModel::setCloudMemory,
                backups = viewModel::backupBrains, onSaveBackup = viewModel::saveBackupKey, onClearBackup = viewModel::clearBackupKey,
                searchKeyHas = viewModel::searchKeyHas, onSaveSearchKey = viewModel::saveSearchKey, onClearSearchKey = viewModel::clearSearchKey,
                voiceLabel = viewModel::voiceLabel,
                onNextVoice = viewModel::nextVoice,
            )
        },
    ) {
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
    ) {
        Header(
            state.isProcessing, state.memoryCount, state.linkedCount, state.llmStatus,
            speaker = state.speakReplies, onSpeaker = viewModel::toggleSpeaker,
            cloudOn = state.cloudEnabled, privateLock = state.privateLock, onLock = viewModel::togglePrivateLock,
            onChats = { drawerScope.launch { chatsDrawer.open() } },
        ) {
            drawerScope.launch { drawer.open() }
        }
        state.update?.let { version ->
            // XARVIS Updater downloads only what changed (~0.1–0.5 MB) and updates everything at once (13 Nov 2026);
            // without it, ask once: get it, or the full APK.
            var chooseUpdate by remember { mutableStateOf(false) }
            Button(
                onClick = {
                    if (!com.xarvis.ai.update.Updates.openUpdater(context, updateAll = true)) chooseUpdate = true
                },
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
            ) { Text("UPDATE TO v$version") }
            if (chooseUpdate) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { chooseUpdate = false },
                    title = { Text("Update XARVIS") },
                    text = {
                        Text(
                            "Small update (recommended): install XARVIS Updater once (1.5 MB). After that every XARVIS update " +
                                "downloads only what changed — usually under 1 MB instead of the whole app (about " +
                                (if (com.xarvis.ai.BuildConfig.FLAVOR == "benco") "62" else "107") + " MB). " +
                                "Install it, open it, and tap its Update button.",
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { chooseUpdate = false; com.xarvis.ai.update.Updates.getUpdater(context) }) {
                            Text("Get XARVIS Updater")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { chooseUpdate = false; com.xarvis.ai.update.Updates.openDownload(context) }) {
                            Text("Full download")
                        }
                    },
                )
            }
        }
        CapabilityRow(state.capabilities)
        // Only take space on the main panel while a download is actually running; otherwise the
        // "download the model" prompt lives in ☰ → BRAIN so it doesn't cover the chat (Rex asked).
        val downloading = state.modelDownload is ModelDownload.Running || state.modelDownload is ModelDownload.Waiting
        if (state.llmStatus == LlmStatus.NotInstalled && downloading) ModelSetup(state.modelDownload, viewModel::downloadModel)

        // The code rain welcomes a new chat, then fades away with Rex's first command.
        val newChat = state.messages.none { it.fromUser }
        val door by viewModel.gate.ui.collectAsStateWithLifecycle()
        val rainAlpha by animateFloatAsState(if (newChat) 1f else 0f, tween(1800), label = "rain")
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (rainAlpha > 0.01f) {
                // ☰ → 🎙 Voice → "Sentinel face": the hooded figure in the rain; off = the plain rain as before.
                if (SentinelFace.enabled(context)) Sentinel(Modifier.matchParentSize(), rainAlpha, state.isProcessing, input.isNotBlank(), sentinelMood(door))
                else CodeRain(Modifier.matchParentSize(), alpha = rainAlpha)
            }
            // The Sentinel's word for Rex when it recognises him: low and quiet, never over the figure.
            SentinelCaption(door, Modifier.align(Alignment.BottomCenter))
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(state.messages) { i, message ->
                    MessageBubble(message, thinking = state.isProcessing && !message.fromUser && i == state.messages.lastIndex)
                }
            }
        }

        if (recentShot != null && photo == null && document == null) {
            val thumb = remember(recentShot) { recentShot?.let { loadThumbnail(context, it.toString()) } }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { photo = recentShot; recentShot = null }.padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (thumb != null) {
                        Image(
                            bitmap = thumb, contentDescription = null,
                            modifier = Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop,
                        )
                    }
                    Spacer(Modifier.size(8.dp))
                    Text("Paste", style = MaterialTheme.typography.labelLarge, color = XarvisCyan)
                    Spacer(Modifier.size(10.dp))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { recentShot = null }) { Text("DISMISS") }
            }
        }
        if (photo != null) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Photo attached. Ask about it, or just tap SEND.",
                    style = MaterialTheme.typography.labelSmall, color = XarvisCyan, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { photo = null }) { Text("REMOVE") }
            }
        }
        if (documentName != null) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_file), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.size(6.dp))
                Text(
                    "$documentName attached. Ask about it, or just tap SEND.",
                    style = MaterialTheme.typography.labelSmall, color = XarvisCyan, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { document = null }) { Text("REMOVE") }
            }
        }
        state.ask?.let { AskCard(it, viewModel::answerAsk) }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlusButton(enabled = !state.isProcessing) { showAttach = true }
            Spacer(Modifier.size(8.dp))
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f).height(InputHeight).rgbGlow(12.dp),
                placeholder = { Text("Command…") },
                singleLine = true,
                shape = InputShape,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedBorderColor = XarvisCyan,
                    unfocusedBorderColor = XarvisCyan.copy(alpha = 0.4f),
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            Spacer(Modifier.size(8.dp))
            if (state.isProcessing) {
                // Stops XARVIS mid-reply, keeping what it wrote so far.
                Button(
                    onClick = viewModel::stop, shape = InputShape, modifier = Modifier.height(InputHeight),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("STOP") }
            } else if (input.isBlank() && photo == null && document == null) {
                // Nothing typed or attached: the mic, like ChatGPT.
                MicButton(listening = listening, enabled = true, onClick = ::startListening)
            } else {
                Button(onClick = ::send, shape = InputShape, modifier = Modifier.height(InputHeight)) { Text("SEND") }
            }
        }
        if (showAttach) {
            AttachSheet(
                listOf(
                    AttachOption(R.drawable.ic_photo_lens, "Photo", "Ask about a picture from your gallery") {
                        pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    AttachOption(R.drawable.ic_photo_lens, "Camera", "Take a photo now and ask about it") { openCamera(false) },
                    AttachOption(R.drawable.ic_file, "File", "Read a PDF, Word, Excel or text file, or convert it") {
                        pickDocument.launch(arrayOf("*/*"))
                    },
                ),
                onDismiss = { showAttach = false },
            )
        }
    }
    }
    }
    }
    }
}

@Composable
private fun Header(
    isProcessing: Boolean, memoryCount: Int, linkedCount: Int, llmStatus: LlmStatus,
    speaker: Boolean, onSpeaker: () -> Unit,
    cloudOn: Boolean, privateLock: Boolean, onLock: () -> Unit,
    onChats: () -> Unit, onMenu: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // ☰: settings (brain, voice, control).
            Text(
                "☰", fontSize = 26.sp, color = XarvisCyan,
                modifier = Modifier.clip(CircleShape).clickable(onClick = onMenu).padding(end = 12.dp, top = 2.dp, bottom = 2.dp),
            )
            RgbTitle()
            Spacer(Modifier.weight(1f))
            if (isProcessing) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = XarvisPurple)
                Spacer(Modifier.size(8.dp))
                Text("PROCESSING", style = MaterialTheme.typography.labelSmall, color = XarvisPurple)
            } else {
                Box(Modifier.size(8.dp).background(XarvisCyan, CircleShape))
                Spacer(Modifier.size(8.dp))
                Text("ONLINE · $memoryCount MEM · $linkedCount LINKED", style = MaterialTheme.typography.labelSmall, color = XarvisMuted)
            }
            // 💬: past chats and "New chat" (the right-hand menu).
            Text(
                "💬", fontSize = 22.sp,
                modifier = Modifier.clip(CircleShape).clickable(onClick = onChats).padding(start = 12.dp, top = 2.dp, bottom = 2.dp),
            )
        }
        val (label, color) = when (llmStatus) {
            LlmStatus.NotInstalled -> "AI MODEL: NOT INSTALLED" to XarvisMuted
            LlmStatus.Loading -> "AI MODEL: LOADING…" to XarvisPurple
            is LlmStatus.Ready -> "AI MODEL: GEMMA 4 ${llmStatus.model} · ${llmStatus.backend} · ON-DEVICE" to XarvisCyan
            is LlmStatus.Failed -> "AI MODEL: FAILED TO LOAD" to MaterialTheme.colorScheme.error
        }
        // The version leads this line so it is never cut off; it shows which update is installed.
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "v${com.xarvis.ai.BuildConfig.VERSION_NAME} · $label", style = MaterialTheme.typography.labelSmall, color = color,
                modifier = Modifier.weight(1f), maxLines = 1,
            )
            // 🔒 keeps everything on the phone (no cloud), shown only when the cloud brain is on.
            if (cloudOn) {
                Text(
                    if (privateLock) "🔒" else "🔓", fontSize = 20.sp,
                    modifier = Modifier.clip(CircleShape).clickable(onClick = onLock).padding(start = 8.dp),
                )
            }
            // 🔊 reads every reply aloud; 🔇 only replies to the mic.
            Text(
                if (speaker) "🔊" else "🔇", fontSize = 20.sp,
                modifier = Modifier.clip(CircleShape).clickable(onClick = onSpeaker).padding(start = 8.dp),
            )
        }
    }
}

/** Shown while this phone has no AI model: a button to download it, then its progress. */
@Composable
internal fun ModelSetup(download: ModelDownload, onDownload: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .border(1.dp, XarvisPurple, RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        when (download) {
            is ModelDownload.Running -> {
                val gb = { bytes: Long -> "%.2f GB".format(bytes / 1_000_000_000.0) }
                val fraction = if (download.total > 0) download.done.toFloat() / download.total else 0f
                Text(
                    "Downloading AI model… ${(fraction * 100).toInt()}%" +
                        if (download.total > 0) " (${gb(download.done)} of ${gb(download.total)})" else "",
                    style = MaterialTheme.typography.bodyMedium, color = XarvisCyan,
                )
                Spacer(Modifier.size(8.dp))
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(), color = XarvisCyan)
                Spacer(Modifier.size(6.dp))
                Text("You can leave XARVIS; the download carries on.", style = MaterialTheme.typography.labelSmall, color = XarvisMuted)
            }
            is ModelDownload.Waiting -> Text(
                "AI model download paused: ${download.why}. It continues by itself.",
                style = MaterialTheme.typography.bodyMedium, color = XarvisPurple,
            )
            else -> {
                if (download is ModelDownload.Failed) {
                    Text("The download failed: ${download.why}.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.size(6.dp))
                }
                Text(
                    "This phone has no AI model yet. Download Gemma 4 (about 2.4 GB, on Wi-Fi or mobile data).",
                    style = MaterialTheme.typography.bodyMedium, color = XarvisCyan,
                )
                Spacer(Modifier.size(8.dp))
                Button(onClick = onDownload) {
                    Text(if (download is ModelDownload.Failed) "TRY AGAIN" else "DOWNLOAD AI MODEL")
                }
            }
        }
    }
}

@Composable
private fun CapabilityRow(capabilities: List<Capability>) {
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(capabilities) { cap ->
            val color = if (cap.available) XarvisCyan else XarvisMuted
            Text(
                text = if (cap.detail.isEmpty()) cap.name else "${cap.name} ${cap.detail}",
                style = MaterialTheme.typography.labelSmall,
                color = color,
                modifier = Modifier
                    .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

/** A message with its sender's picture: XARVIS on the left (animated while [thinking]), Rex on the right. */
@Composable
private fun MessageBubble(message: ChatMessage, thinking: Boolean) {
    val accent = if (message.fromUser) XarvisPurple else XarvisCyan
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.fromUser) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!message.fromUser) {
            XarvisAvatar(thinking)
            Spacer(Modifier.size(8.dp))
        }
        Column(
            Modifier
                .weight(1f, fill = false)
                .widthIn(max = 300.dp)
                // Capsule-shaped bubbles (Rex asked).
                .background(MaterialTheme.colorScheme.surface, BubbleShape)
                .border(1.dp, accent.copy(alpha = 0.4f), BubbleShape)
                .padding(horizontal = 18.dp, vertical = 12.dp)
        ) {
            message.imagePath?.let { path ->
                val bitmap = remember(path) { BitmapFactory.decodeFile(path)?.asImageBitmap() }
                if (bitmap != null) {
                    Image(
                        bitmap, contentDescription = "Photo you sent",
                        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).padding(bottom = 6.dp),
                        contentScale = ContentScale.Fit,
                    )
                }
            }
            message.attachment?.let { name -> FileLine(name) }
            // Pictures XARVIS fetched go in a neat grid at the top (like ChatGPT), not stacked cards.
            val photos = message.files.filter { it.mime.startsWith("image/") }
            val otherFiles = message.files.filter { !it.mime.startsWith("image/") }
            if (photos.size >= 2) PhotoGrid(photos)
            // SelectionContainer lets Rex long-press to select and copy XARVIS's text (he asked).
            SelectionContainer {
                Text(
                    if (message.text.isEmpty()) androidx.compose.ui.text.AnnotatedString("thinking…") else if (message.fromUser) androidx.compose.ui.text.AnnotatedString(message.text) else mdText(message.text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (message.text.isEmpty()) XarvisMuted else MaterialTheme.colorScheme.onSurface,
                )
            }
            // A single picture still shows as a card; 2+ are in the grid above.
            if (photos.size < 2) photos.forEach { FileCard(it) }
            otherFiles.forEach { FileCard(it) }
            // Where the answer came from, so Rex always sees if anything went to the cloud.
            message.via?.takeIf { !message.fromUser && message.text.isNotEmpty() }?.let { via ->
                Text(
                    when {
                        via.startsWith("on-device") -> "· $via"     // "· on-device" [· cloud: reason]
                        via.startsWith("via ") -> "· $via"          // "· via Gemini (cloud)", "· via Gemini + Groq (cloud)"
                        else -> "· via $via"                        // a linked phone's name [· cloud: reason]
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (via.contains("(cloud)")) XarvisPurple else XarvisMuted,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        if (message.fromUser) {
            Spacer(Modifier.size(8.dp))
            UserAvatar()
        }
    }
}

@Composable
private fun FileLine(name: String) {
    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.ic_file), contentDescription = null, modifier = Modifier.size(22.dp))
        Spacer(Modifier.size(6.dp))
        Text(name, style = MaterialTheme.typography.bodyMedium, color = XarvisCyan)
    }
}

/** A compact 2-up grid of fetched pictures (tap to open full-size), like ChatGPT's photo strip. */
@Composable
private fun PhotoGrid(photos: List<SavedFile>) {
    val context = LocalContext.current
    Column(Modifier.padding(top = 4.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        photos.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                row.forEach { file ->
                    val bitmap = remember(file.uri) { loadThumbnail(context, file.uri) }
                    Box(
                        Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { openFile(context, file) },
                    ) {
                        if (bitmap != null) {
                            Image(bitmap, file.name, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** A file XARVIS made or fetched: a picture preview for images, its name, then OPEN and SHARE. */
@Composable
private fun FileCard(file: SavedFile) {
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .border(1.dp, XarvisCyan.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        if (file.mime.startsWith("image/")) {
            val bitmap = remember(file.uri) { loadThumbnail(context, file.uri) }
            bitmap?.let {
                Image(
                    it, contentDescription = file.name,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp).padding(top = 4.dp),
                    contentScale = ContentScale.Fit,
                )
            }
        }
        FileLine(file.name)
        Row {
            TextButton(onClick = { openFile(context, file) }) { Text("OPEN") }
            TextButton(onClick = { shareFile(context, file) }) { Text("SHARE") }
        }
    }
}

/** Loads a small bitmap for a saved image (content:// or a file path), or null if it can't. */
private fun loadThumbnail(context: Context, uri: String): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
    val bmp = if (uri.startsWith("content://")) {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it, null, opts) }
    } else {
        BitmapFactory.decodeFile(uri, opts)
    }
    bmp?.asImageBitmap()
}.getOrNull()

private fun openFile(context: Context, file: SavedFile) {
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(file.uri), file.mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startChooser(context, Intent.createChooser(view, "Open ${file.name}"))
}

private fun shareFile(context: Context, file: SavedFile) {
    val send = Intent(Intent.ACTION_SEND).setType(file.mime).putExtra(Intent.EXTRA_STREAM, Uri.parse(file.uri))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startChooser(context, Intent.createChooser(send, "Share ${file.name}"))
}

/**
 * The phone's default-apps settings, where XARVIS can be chosen as the digital assistant
 * (then the assistant button or gesture opens XARVIS Voice).
 */
private fun openAssistantSettings(context: Context) {
    val tries = listOf(
        Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (intent in tries) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (e: Exception) {
            // try the next screen
        }
    }
}

private fun startChooser(context: Context, intent: Intent) {
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        android.widget.Toast.makeText(context, "No app on this phone can open it.", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/** The command bar's shape and height: "+", the text box and the mic/SEND/STOP all match (Rex asked). */
internal val InputShape = RoundedCornerShape(12.dp)
internal val InputHeight = 56.dp

/** Chat bubbles: capsules. */
private val BubbleShape = RoundedCornerShape(28.dp)

/** "Take a photo": the phone's camera app shoots straight into Pictures/XARVIS ([setShot] keeps the Uri). */
private fun openCameraNow(
    context: android.content.Context,
    selfie: Boolean,
    setShot: (Uri?) -> Unit,
    launcher: androidx.activity.result.ActivityResultLauncher<Intent>,
) {
    val uri = com.xarvis.ai.files.CameraShots.create(context) ?: return
    setShot(uri)
    try {
        launcher.launch(com.xarvis.ai.files.CameraShots.intent(uri, selfie))
    } catch (e: Exception) {
        setShot(null)
        com.xarvis.ai.files.CameraShots.discard(context, uri)
        android.widget.Toast.makeText(context, "No camera app answered.", android.widget.Toast.LENGTH_LONG).show()
    }
}


/**
 * The header's "XARVIS" (Rex, 17 Nov 2026: "bold, RGB colour & strong appearance"): heaviest weight, a rainbow
 * gradient that flows through the letters, and a glow whose colour follows it.
 */
@Composable
private fun RgbTitle() {
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "rgb")
    val p by t.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(4000, easing = androidx.compose.animation.core.LinearEasing),
        ),
        label = "rgbShift",
    )
    val span = 420f
    val rgb = listOf(
        androidx.compose.ui.graphics.Color(0xFFFF1744), androidx.compose.ui.graphics.Color(0xFFFFEA00),
        androidx.compose.ui.graphics.Color(0xFF00E676), androidx.compose.ui.graphics.Color(0xFF00E5FF),
        androidx.compose.ui.graphics.Color(0xFF2979FF), androidx.compose.ui.graphics.Color(0xFFD500F9),
        androidx.compose.ui.graphics.Color(0xFFFF1744),
    )
    val brush = androidx.compose.ui.graphics.Brush.linearGradient(
        colors = rgb,
        start = androidx.compose.ui.geometry.Offset(p * span, 0f),
        end = androidx.compose.ui.geometry.Offset(p * span + span, span * 0.25f),
        tileMode = androidx.compose.ui.graphics.TileMode.Repeated,
    )
    val glow = androidx.compose.ui.graphics.Color.hsv((p * 360f) % 360f, 1f, 1f)
    Text(
        "XARVIS",
        style = MaterialTheme.typography.titleLarge.copy(
            brush = brush,
            // The theme's monospace has no heavy weight; Roboto Black does.
            fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Black,
            fontSize = 27.sp,
            letterSpacing = 4.sp,
            shadow = androidx.compose.ui.graphics.Shadow(color = glow.copy(alpha = 0.85f), blurRadius = 18f),
        ),
    )
}
