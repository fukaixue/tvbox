package com.tvbox.app

import android.Manifest
import android.content.Intent
import android.content.ClipData
import android.util.Log
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.annotation.SuppressLint
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import com.tvbox.app.data.videoSourceCatalogRepository
import com.tvbox.app.data.LiveLinePreferences
import com.tvbox.app.data.LocalTvSourceFileReader
import com.tvbox.app.data.DefaultDoubanHotRepository
import com.tvbox.app.data.DefaultMovieRepository
import com.tvbox.app.data.HybridMovieRepository
import com.tvbox.app.data.SharedAppSettingsRepository
import com.tvbox.app.data.SharedDoubanHotCache
import com.tvbox.app.data.SharedHistoryRepository
import com.tvbox.app.data.SharedPlaybackHealthRepository
import com.tvbox.app.data.SharedPlatformLiveFavoritesRepository
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tvbox.app.ui.TvBoxApp
import com.tvbox.app.ui.TvBoxViewModel
import com.tvbox.app.ui.TvScreen
import com.tvbox.app.ui.SearchMenuShortcut
import com.tvbox.app.ui.theme.TVBoxTheme
import java.io.File

class MainActivity : ComponentActivity() {
    private val searchMenuShortcut = SearchMenuShortcut()
    private val viewModel: TvBoxViewModel by viewModels {
        TvBoxViewModelFactory(this)
    }
    private var speechRecognizer: SpeechRecognizer? = null
    private val speechPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startInAppSpeechRecognition()
        } else {
            viewModel.showAiMessage("没有麦克风权限，无法语音找片")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state = viewModel.state.collectAsStateWithLifecycle().value
            TVBoxTheme(
                theme = state.appSettings.theme,
                fontScale = state.appSettings.fontScale,
            ) {
                BackHandler(enabled = state.screen != com.tvbox.app.ui.TvScreen.Home) {
                    viewModel.goBack()
                }
                TvBoxApp(
                    state = state,
                    actions = viewModel,
                    onStartAiVoiceInput = ::startAiVoiceInput,
                )
            }
        }
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount > 0 && viewModel.state.value.screen == com.tvbox.app.ui.TvScreen.Home
        ) return true
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            val current = viewModel.state.value
            val mode = current.phoneSearchMode.takeUnless {
                current.screen == TvScreen.AiRecommend && !current.aiInputEnabled
            }
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (searchMenuShortcut.keyDown(mode, event.repeatCount)) return true
                KeyEvent.ACTION_UP -> {
                    val result = searchMenuShortcut.keyUp(mode, current.phoneSearchDialogVisible, event.isCanceled)
                    if (result.openScanner) viewModel.openPhoneSearchDialog()
                    if (result.consumed) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        viewModel.syncVideoSources()
    }

    override fun onPause() {
        searchMenuShortcut.reset()
        super.onPause()
    }

    private fun startAiVoiceInput() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            viewModel.showAiMessage("请允许麦克风权限后再语音找片")
            speechPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startInAppSpeechRecognition()
    }

    private fun startInAppSpeechRecognition() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            viewModel.showAiMessage("当前设备不支持语音识别，请使用文字输入")
            return
        }
        val speechServicePackage = resolveSpeechRecognitionServicePackage()
        if (speechServicePackage != null && !hasMicrophonePermission(speechServicePackage)) {
            viewModel.showAiMessage("系统语音服务缺少麦克风权限，请允许后再试")
            openSpeechServiceSettings(speechServicePackage)
            return
        }

        releaseSpeechRecognizer()
        viewModel.startAiVoiceListening()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(createSpeechRecognitionListener())
            startListening(createSpeechRecognitionIntent())
        }
    }

    private fun createSpeechRecognitionIntent(): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "说出你的找片需求")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
    }

    private fun createSpeechRecognitionListener(): RecognitionListener {
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                viewModel.startAiVoiceListening()
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                releaseSpeechRecognizer(cancel = false)
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    resolveSpeechRecognitionServicePackage()
                        ?.takeIf { !hasMicrophonePermission(it) }
                        ?.let(::openSpeechServiceSettings)
                }
                viewModel.showAiMessage(speechErrorMessage(error))
            }

            override fun onResults(results: Bundle?) {
                releaseSpeechRecognizer(cancel = false)
                handleSpeechResults(results)
            }

            override fun onPartialResults(partialResults: Bundle?) = Unit

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }
    }

    private fun handleSpeechResults(results: Bundle?) {
        val text = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        if (text.isBlank()) {
            viewModel.showAiMessage("没有听清，请再说一次")
        } else {
            viewModel.submitAiRecommendation(text)
        }
    }

    private fun releaseSpeechRecognizer(cancel: Boolean = true) {
        if (cancel) {
            speechRecognizer?.cancel()
        }
        speechRecognizer?.destroy()
        speechRecognizer = null
    }

    private fun resolveSpeechRecognitionServicePackage(): String? {
        val intent = Intent(RecognitionService.SERVICE_INTERFACE)
        val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentServices(intent, 0)
        }
        return services.firstOrNull()?.serviceInfo?.packageName
    }

    private fun hasMicrophonePermission(packageName: String): Boolean {
        return packageManager.checkPermission(Manifest.permission.RECORD_AUDIO, packageName) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun openSpeechServiceSettings(packageName: String) {
        Toast.makeText(this, "请允许系统语音服务使用麦克风", Toast.LENGTH_LONG).show()
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
            .onFailure {
                Toast.makeText(this, "无法打开系统语音服务设置，请在系统设置中手动允许麦克风权限", Toast.LENGTH_LONG).show()
            }
    }

    override fun onDestroy() {
        releaseSpeechRecognizer()
        super.onDestroy()
    }
}

private class TvBoxViewModelFactory(
    private val activity: ComponentActivity,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return TvBoxViewModel(
            repository = HybridMovieRepository(activity.applicationContext),
            doubanHotRepository = DefaultDoubanHotRepository(
                cache = SharedDoubanHotCache(activity.applicationContext),
            ),
            videoSourceCatalogRepository = videoSourceCatalogRepository(activity.applicationContext),
            appSettingsRepository = SharedAppSettingsRepository(activity.applicationContext),
            playbackHealthRepository = SharedPlaybackHealthRepository(activity.applicationContext),
            liveLinePreferences = LiveLinePreferences(activity.applicationContext),
            historyRepository = SharedHistoryRepository(activity.applicationContext),
            platformLiveFavoritesRepository = SharedPlatformLiveFavoritesRepository(activity.applicationContext),
            localTvFileReader = LocalTvSourceFileReader(activity.applicationContext)::read,
        ) as T
    }
}

private fun speechErrorMessage(error: Int): String {
    return when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "麦克风录音异常，请检查权限"
        SpeechRecognizer.ERROR_CLIENT -> "语音识别已取消，请再试一次"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "系统语音服务缺少麦克风权限，请允许后再试"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER,
        -> "语音识别网络异常，请稍后再试"
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
        -> "没有听清，请再说一次"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "语音识别正在准备，请稍后再试"
        else -> "语音识别失败，请再试一次"
    }
}

