package org.futo.inputmethod.latin.openwispr

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.openwispr.FailedSpeechStore
import app.openwispr.LocalAsrModelManager
import app.openwispr.LocalSpeechRuntime
import app.openwispr.OpenWisprConfig
import app.openwispr.OpenWisprProvider
import app.openwispr.VoiceSetupProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.futo.inputmethod.latin.R
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.inputmethod.latin.uix.setSetting
import org.futo.inputmethod.latin.uix.settings.UserSettingsMenu
import org.futo.inputmethod.latin.uix.settings.userSettingDecorationOnly

val OpenWisprSpeechMenu = UserSettingsMenu(
    title = R.string.openwispr_speech_provider_title,
    navPath = "openwisprVoice",
    registerNavPath = true,
    settings = listOf(userSettingDecorationOnly { OpenWisprSpeechSettings() }),
)

val OpenWisprRefinementMenu = UserSettingsMenu(
    title = R.string.openwispr_refinement_title,
    navPath = "openwisprRefinement",
    registerNavPath = true,
    settings = listOf(userSettingDecorationOnly { OpenWisprRefinementSettings() }),
)

@Composable
private fun OpenWisprSpeechSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val localRuntime = remember(context) { LocalSpeechRuntime.get(context) }
    val downloadState by localRuntime.models.downloadState.collectAsState()
    val catalogVersion by localRuntime.models.catalogVersion.collectAsState()
    val warmModelId by localRuntime.engine.warmModelId.collectAsState()

    var config by remember { mutableStateOf(OpenWisprConfigStore.load(context)) }
    var saved by remember { mutableStateOf(false) }

    val effectiveLocalInstalled = remember(config.localModelId, catalogVersion) {
        localRuntime.models.isInstalled(config.localModelId)
    }
    val effectiveConfig = config.copy(localModelInstalled = effectiveLocalInstalled)

    val setupStore = remember { VoiceSetupStore(context) }
    var progress by remember { mutableStateOf(setupStore.load(effectiveConfig.isConfigured)) }
    val update: (VoiceSetupProgress) -> Unit = {
        progress = it
        setupStore.save(it)
    }
    val failedSpeech = remember { FailedSpeechStore(context.noBackupFilesDir) }
    var recovery by remember { mutableStateOf(failedSpeech.exists()) }

    SettingsForm {
        VoiceSetupHeader(progress, update)
        if (progress.active && progress.step == 1) {
            VoiceSetupMicrophone { update(progress.next(true)) }
        } else if (progress.active && progress.step == 2) {
            VoiceSetupTest(progress, update, onSettings = { update(progress.copy(step = 0)) },
                onRecoveryChanged = { recovery = it })
        }
        if (recovery && !(progress.active && progress.step == 2)) {
            SpeechRecoveryControls(failedSpeech, onResolved = { recovery = false },
                onSettings = { update(progress.copy(active = true, step = 0)) })
        }
        if (!progress.active || progress.step == 0) {
            NetworkDisclosure(effectiveConfig)
            ProviderPicker(
                title = "Speech provider",
                selected = effectiveConfig.provider,
                providers = OpenWisprProvider.entries,
                onSelect = { selected ->
                    val nextModelId = if (selected == OpenWisprProvider.LOCAL && !localRuntime.models.isInstalled(config.localModelId)) {
                        localRuntime.models.anyInstalledModelId() ?: config.localModelId
                    } else {
                        config.localModelId
                    }
                    config = config.copy(
                        provider = selected,
                        localModelId = nextModelId,
                        localModelInstalled = localRuntime.models.isInstalled(nextModelId),
                    )
                    saved = false
                },
            )
            if (effectiveConfig.provider == OpenWisprProvider.LOCAL) {
                LocalModelCatalog(
                    selectedModelId = effectiveConfig.localModelId,
                    downloadState = downloadState,
                    catalogVersion = catalogVersion,
                    warmModelId = warmModelId,
                    models = localRuntime.models,
                    onSelectModel = { modelId ->
                        val next = config.copy(
                            provider = OpenWisprProvider.LOCAL,
                            localModelId = modelId,
                            localModelInstalled = localRuntime.models.isInstalled(modelId),
                        )
                        config = next
                        saved = false
                        if (next.localModelInstalled) {
                            localRuntime.engine.warmUpAsync(modelId)
                        }
                    },
                    onDownloadModel = { modelId ->
                        localRuntime.models.startDownload(modelId) { downloadedId ->
                            scope.launch {
                                val next = config.copy(
                                    provider = OpenWisprProvider.LOCAL,
                                    localModelId = downloadedId,
                                    localModelInstalled = true,
                                )
                                config = next
                                withContext(Dispatchers.IO) { OpenWisprConfigStore.save(context, next) }
                                saved = true
                                if (progress.active) update(progress.providerSaved())
                            }
                        }
                    },
                    onCancelDownload = { localRuntime.models.cancelDownload() },
                    onDeleteModel = { modelId ->
                        localRuntime.models.deleteModel(modelId) {
                            localRuntime.engine.unload(onlyIfModelId = modelId)
                        }
                        if (config.localModelId == modelId) {
                            val fallback = localRuntime.models.anyInstalledModelId() ?: modelId
                            config = config.copy(
                                localModelId = fallback,
                                localModelInstalled = localRuntime.models.isInstalled(fallback),
                            )
                            saved = false
                        }
                    },
                )
            } else {
                ProviderOnboarding(effectiveConfig.provider)
                SecretField(
                    value = effectiveConfig.keyFor(effectiveConfig.provider),
                    label = "${effectiveConfig.provider.displayName} API key",
                    onValueChange = {
                        config = when (effectiveConfig.provider) {
                            OpenWisprProvider.GROQ -> config.copy(groqApiKey = it)
                            OpenWisprProvider.OPEN_ROUTER -> config.copy(openRouterApiKey = it)
                            OpenWisprProvider.LOCAL -> config
                        }
                        saved = false
                    },
                )
                OutlinedTextField(
                    value = effectiveConfig.modelFor(effectiveConfig.provider),
                    onValueChange = {
                        config = when (effectiveConfig.provider) {
                            OpenWisprProvider.GROQ -> config.copy(groqModel = it)
                            OpenWisprProvider.OPEN_ROUTER -> config.copy(openRouterModel = it)
                            OpenWisprProvider.LOCAL -> config
                        }
                        saved = false
                    },
                    label = { Text("Transcription model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = effectiveConfig.language,
                    onValueChange = { config = config.copy(language = it); saved = false },
                    label = { Text("Language code") },
                    supportingText = { Text("Blank detects language automatically. Example: en, es, ar") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Button(enabled = effectiveConfig.isConfigured, modifier = Modifier.fillMaxWidth(), onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { OpenWisprConfigStore.save(context, effectiveConfig) }
                    if (effectiveConfig.provider == OpenWisprProvider.LOCAL && effectiveConfig.localModelInstalled) {
                        localRuntime.engine.warmUpAsync(effectiveConfig.localModelId)
                    }
                    saved = true
                    if (progress.active) update(progress.providerSaved())
                }
            }) { Text(if (progress.active) "Save and continue" else if (saved) "Saved" else "Save") }
        }
    }
}

@Composable
private fun LocalModelCatalog(
    selectedModelId: String,
    downloadState: LocalAsrModelManager.DownloadState,
    catalogVersion: Int,
    warmModelId: String?,
    models: LocalAsrModelManager,
    onSelectModel: (String) -> Unit,
    onDownloadModel: (String) -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteModel: (String) -> Unit,
) {
    val activeDownload = downloadState as? LocalAsrModelManager.DownloadState.Downloading
    val downloadError = downloadState as? LocalAsrModelManager.DownloadState.Error

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Download a neural model to transcribe completely offline with Parakeet or Moonshine. Models stay on this device and are not backed up to the cloud.",
            style = MaterialTheme.typography.bodySmall,
        )
        LocalAsrModelManager.CATALOG.forEach { spec ->
            val installed = remember(catalogVersion, spec.id) { models.isInstalled(spec.id) }
            val isSelected = selectedModelId == spec.id
            val isDownloadingThis = activeDownload?.modelId == spec.id
            val errorForThis = downloadError?.takeIf { it.modelId == spec.id }
            val isWarm = installed && warmModelId == spec.id

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (isSelected && installed) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(spec.name, style = MaterialTheme.typography.titleMedium)
                            Text(spec.subtitle, style = MaterialTheme.typography.bodySmall)
                        }
                        Text(spec.sizeLabel, style = MaterialTheme.typography.labelMedium)
                    }

                    val statusText = when {
                        isDownloadingThis -> {
                            val dl = activeDownload!!
                            val doneMb = dl.downloadedBytes / (1024 * 1024)
                            val totalMb = (dl.totalBytes / (1024 * 1024)).coerceAtLeast(1)
                            "Downloading ${dl.fileIndex}/${dl.totalFiles} (${dl.fileName}) · $doneMb / $totalMb MB"
                        }
                        isSelected && isWarm -> "Selected · ready in memory"
                        isSelected && installed -> "Selected · downloaded"
                        installed -> "Downloaded"
                        else -> "Not downloaded"
                    }
                    Text(statusText, style = MaterialTheme.typography.labelSmall)

                    if (isDownloadingThis) {
                        LinearProgressIndicator(
                            progress = { activeDownload!!.fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    errorForThis?.let { err ->
                        Text(
                            err.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            isDownloadingThis -> {
                                OutlinedButton(onClick = onCancelDownload) {
                                    Text("Cancel")
                                }
                            }
                            installed -> {
                                if (!isSelected) {
                                    Button(onClick = { onSelectModel(spec.id) }) {
                                        Text("Use model")
                                    }
                                }
                                TextButton(onClick = { onDeleteModel(spec.id) }) {
                                    Text("Delete")
                                }
                            }
                            else -> {
                                Button(
                                    enabled = activeDownload == null,
                                    onClick = { onDownloadModel(spec.id) },
                                ) {
                                    Text("Download")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenWisprRefinementSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf(OpenWisprConfigStore.load(context)) }
    var saved by remember { mutableStateOf(false) }

    SettingsForm {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Refine transcript", style = MaterialTheme.typography.titleMedium)
                Text(
                    "If refinement fails, raw transcript is inserted.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = config.refinementEnabled,
                onCheckedChange = { config = config.copy(refinementEnabled = it); saved = false },
            )
        }
        ProviderPicker(
            title = "Refinement provider",
            selected = config.refinementProvider,
            providers = OpenWisprProvider.remoteEntries,
            onSelect = { config = config.copy(refinementProvider = it); saved = false },
        )
        ProviderOnboarding(config.refinementProvider)
        SecretField(
            value = config.keyFor(config.refinementProvider),
            label = "${config.refinementProvider.displayName} API key",
            onValueChange = {
                config = when (config.refinementProvider) {
                    OpenWisprProvider.GROQ -> config.copy(groqApiKey = it)
                    OpenWisprProvider.OPEN_ROUTER -> config.copy(openRouterApiKey = it)
                    OpenWisprProvider.LOCAL -> config
                }
                saved = false
            },
        )
        OutlinedTextField(
            value = config.refinementModel,
            onValueChange = {
                config = when (config.refinementProvider) {
                    OpenWisprProvider.GROQ -> config.copy(groqRefinementModel = it)
                    OpenWisprProvider.OPEN_ROUTER -> config.copy(openRouterRefinementModel = it)
                    OpenWisprProvider.LOCAL -> config
                }
                saved = false
            },
            label = { Text("Refinement model") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = config.refinementPrompt,
            onValueChange = { config = config.copy(refinementPrompt = it); saved = false },
            label = { Text("Refinement instructions") },
            minLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
        SaveButton(
            saved = saved,
            enabled = !config.refinementEnabled || (
                config.keyFor(config.refinementProvider).isNotBlank() &&
                    config.refinementModel.isNotBlank() &&
                    config.refinementPrompt.isNotBlank()
                ),
        ) {
            scope.launch {
                withContext(Dispatchers.IO) { OpenWisprConfigStore.save(context, config) }
                saved = true
            }
        }
    }
}

@Composable
private fun SettingsForm(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        content()
    }
}

@Composable
private fun NetworkDisclosure(config: OpenWisprConfig) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val summary = if (config.provider == OpenWisprProvider.LOCAL) {
            val modelName = LocalAsrModelManager.specFor(config.localModelId).name
            if (config.refinementEnabled) {
                "Audio is transcribed on this device with $modelName. Refinement sends transcript text to ${config.refinementProvider.displayName}."
            } else {
                "Audio is transcribed on this device with $modelName. Nothing leaves your phone."
            }
        } else {
            "Final audio goes to ${config.provider.displayName}. " +
                if (config.refinementEnabled) "Refinement sends transcript text to ${config.refinementProvider.displayName}." else "Refinement is off."
        }
        Text(summary, style = MaterialTheme.typography.bodyMedium)
        Text(
            if (config.provider == OpenWisprProvider.LOCAL) {
                "Model weights download once over HTTPS from Hugging Face. Voice activity detection (Silero VAD) and keyboard typing stay on this device."
            } else if (config.secureStorageAvailable) {
                "API keys are encrypted on this device. Voice activity detection, live preview, and keyboard typing stay on this device."
            } else {
                "Secure storage is unavailable. API keys remain only until this process stops."
            },
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun ProviderPicker(
    title: String,
    selected: OpenWisprProvider,
    providers: List<OpenWisprProvider> = OpenWisprProvider.entries,
    onSelect: (OpenWisprProvider) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            providers.forEach { provider ->
                FilterChip(
                    selected = provider == selected,
                    onClick = { onSelect(provider) },
                    label = { Text(provider.displayName) },
                )
            }
        }
    }
}

data class ProviderOnboardingDetails(
    val message: String,
    val action: String,
    val url: String,
)

fun providerOnboardingDetails(provider: OpenWisprProvider): ProviderOnboardingDetails =
    when (provider) {
        OpenWisprProvider.LOCAL -> ProviderOnboardingDetails(
            "Transcribe offline using Parakeet TDT 0.6B or Moonshine Base via sherpa-onnx. No API key required.",
            "Hugging Face models",
            "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
        )
        OpenWisprProvider.GROQ -> ProviderOnboardingDetails(
            "Recommended cloud option: Groq is the fastest free default. Create a key, paste it below, and save.",
            "Create Groq API key",
            "https://console.groq.com/keys",
        )
        OpenWisprProvider.OPEN_ROUTER -> ProviderOnboardingDetails(
            "OpenRouter uses NVIDIA Parakeet for transcription and Qwen 3.6 27B for cleanup by default.",
            "Create OpenRouter API key",
            "https://openrouter.ai/keys",
        )
    }

@Composable
private fun ProviderOnboarding(provider: OpenWisprProvider) {
    val context = LocalContext.current
    val onboarding = providerOnboardingDetails(provider)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(onboarding.message, style = MaterialTheme.typography.bodySmall)
        Button(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(onboarding.url)))
        }) {
            Text(onboarding.action)
        }
    }
}

@Composable
private fun SecretField(
    value: String,
    label: String,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SaveButton(saved: Boolean, enabled: Boolean, onSave: () -> Unit) {
    Button(onClick = onSave, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(if (saved) "Saved" else "Save")
    }
}

val OpenWisprFloatingMicMenu = UserSettingsMenu(
    title = R.string.openwispr_floating_mic_title,
    navPath = "openwisprFloatingMic",
    registerNavPath = true,
    settings = listOf(userSettingDecorationOnly { OpenWisprFloatingMicSettings() }),
)

@Composable
private fun OpenWisprFloatingMicSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(FloatingMicService.isEnabled(context)) }
    var hideInBanking by remember { mutableStateOf(context.getSetting(FLOATING_MIC_HIDE_IN_BANKING_APPS)) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        // Re-check after returning from Android's accessibility settings.
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) enabled = FloatingMicService.isEnabled(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    SettingsForm {
        Text("A small mic bubble stays on screen, so you can dictate into any text field, with or without the keyboard.")
        Text("Tap the bubble to start, tap again to stop. Long-press cancels a recording; when idle it opens options, including hiding the keyboard so you type by voice only. Drag it and it springs to the nearest screen edge.")
        Text("The Floating mic button in the keyboard toolbar switches the bubble on and off.")
        Text("Android requires accessibility access for this. OpenWispr uses it only to find the focused text field and insert your dictation. The bubble never listens or draws on the lockscreen or in password fields.")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Auto-hide in banking & payment apps", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Hides the floating bubble over banking, UPI, wallet, and authenticator apps so they don't block touches.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = hideInBanking,
                onCheckedChange = { checked ->
                    hideInBanking = checked
                    scope.launch { context.setSetting(FLOATING_MIC_HIDE_IN_BANKING_APPS, checked) }
                },
            )
        }
        Text(
            if (enabled) "Floating mic is on." else "Floating mic is off.",
            style = MaterialTheme.typography.titleMedium,
        )
        Button(onClick = {
            context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }) {
            Text(if (enabled) "Turn off in accessibility settings" else "Turn on in accessibility settings")
        }
        if (!enabled) {
            Text("If Android says the setting is restricted, open OpenWispr's app info, tap ⋮ and choose “Allow restricted settings”, then try again.")
            TextButton(onClick = {
                context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Open app info") }
        }
    }
}
