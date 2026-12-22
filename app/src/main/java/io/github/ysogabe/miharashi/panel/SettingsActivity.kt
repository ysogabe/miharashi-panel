package io.github.ysogabe.miharashi.panel

import android.Manifest
import android.app.Activity
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import io.github.ysogabe.miharashi.panel.muse.AndroidMusePairingController
import io.github.ysogabe.miharashi.panel.muse.AndroidBtNamePort
import io.github.ysogabe.miharashi.panel.muse.BtNameGuard
import io.github.ysogabe.miharashi.panel.muse.MuseAppServices
import io.github.ysogabe.miharashi.panel.muse.MusePairingController
import io.github.ysogabe.miharashi.panel.muse.MuseStore
import io.github.ysogabe.miharashi.panel.muse.MuseStoreState
import io.github.ysogabe.miharashi.panel.muse.MuseText
import io.github.ysogabe.miharashi.panel.muse.MuseTokenKeeper
import io.github.ysogabe.miharashi.panel.muse.PairingEndReason
import io.github.ysogabe.miharashi.panel.muse.PairingStartResult
import io.github.ysogabe.miharashi.panel.muse.PairingUiState
import io.github.ysogabe.miharashi.panel.muse.SdkTokenImportResult
import io.github.ysogabe.miharashi.panel.muse.SharedPrefsBtNameStorage
import java.io.File
import java.util.Locale

/**
 * ホストの URL とトークンの入力。最初の実装は手入力(設計書 §5.5)。
 * 長いトークンは、欄を選んでから `adb shell input text '<token>'` で入れると楽。
 */
class SettingsActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var url: EditText
    private lateinit var token: EditText
    private lateinit var sleep: EditText
    private lateinit var result: TextView
    private lateinit var autoBrightness: CheckBox
    private lateinit var darkOff: CheckBox
    private lateinit var darkLux: EditText
    private lateinit var sensorStatus: TextView
    private lateinit var light: LightSensorReader
    private lateinit var bridgeUrl: EditText
    private lateinit var bridgeToken: EditText
    private lateinit var bridgeResult: TextView
    private lateinit var autoSwitch: CheckBox
    private lateinit var gateLux: EditText
    private lateinit var gateSeconds: EditText
    private lateinit var autoListen: CheckBox
    private lateinit var daidaiIdle: EditText
    private lateinit var autoSwitchStatus: TextView
    private lateinit var bridgeTestButton: Button

    private lateinit var routeGroup: RadioGroup
    private lateinit var routeMuse: RadioButton
    private lateinit var routeBridge: RadioButton
    private lateinit var routeOff: RadioButton

    private lateinit var museStore: MuseStore
    private lateinit var museTokenKeeper: MuseTokenKeeper
    private var sharedTokenKeeper = false
    private val museStateListener: () -> Unit = {
        runOnUiThread { if (uiReady) renderMuseSection() }
    }
    private lateinit var musePairing: MusePairingController
    private lateinit var btNameGuard: BtNameGuard
    private lateinit var museStateText: TextView
    private lateinit var museMessageText: TextView
    private lateinit var musePairButton: Button
    private lateinit var museUnpairButton: Button
    private lateinit var museUnpairConfirmButton: Button
    private lateinit var museUnpairCancelButton: Button
    private lateinit var museSecurityNote: TextView
    private var unpairConfirming = false
    private var uiReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.rgb(8, 11, 16))
        }
        fun caption(s: String) = TextView(this).apply {
            text = s
            setTextColor(Color.rgb(132, 146, 162))
            textSize = 14f
        }
        root.addView(caption("キオスクの URL"))
        url = EditText(this).apply {
            setText(settings.url.ifEmpty { "http://" })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        root.addView(url, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(caption("トークン(/etc/miharashi/panel.token)"))
        token = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(settings.token)
            setTextColor(Color.WHITE)
            isSingleLine = true
            // setSingleLine は変換を上書きするので、パスワードのマスクを最後に指定する。
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        root.addView(token, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(caption("時計表示までの分(0 = 無効)"))
        sleep = EditText(this).apply {
            setText(settings.sleepMinutes.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        root.addView(sleep, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        sensorStatus = caption("照度センサーを確認中…")
        root.addView(sensorStatus)
        light = LightSensorReader(this) { lux ->
            sensorStatus.text = when {
                light.name == null -> "照度センサー: 利用不可（従来の明るさで動作）"
                !light.registered -> "照度センサー: 読み取り不可（従来の明るさで動作）"
                lux == null -> "照度センサー: ${light.name} / 有効な値を待機中"
                else -> String.format(Locale.ROOT, "照度センサー: %s / 現在 %.2f lx", light.name, lux)
            }
        }
        autoBrightness = CheckBox(this).apply {
            text = "照度に合わせてShow 5の明るさ・コントラストを調整"
            setTextColor(Color.WHITE)
            isChecked = settings.autoBrightness
        }
        root.addView(autoBrightness)
        root.addView(caption("操作盤・時計の明るさを5〜100%に調整し、明るい場所ではコントラストも上げます。設定画面はシステムの明るさです。"))
        darkOff = CheckBox(this).apply {
            text = "真っ暗な状態が30秒続いたらmiharashiを消灯"
            setTextColor(Color.WHITE)
            isChecked = settings.darkOff
        }
        root.addView(darkOff)
        root.addView(caption("本体が「自動」のときだけ消灯します。「点灯」「消灯」の手動指定を優先します。"))
        root.addView(caption("暗闇とみなす照度（0〜100 lx、初期値1 lx以下）"))
        darkLux = EditText(this).apply {
            setText(settings.darkLux.toString())
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        root.addView(darkLux, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(caption("明るくなっても自動点灯はしません。再点灯は操作盤の「点灯」か「自動」で行います。"))
        root.addView(caption("手動操作後は一度明るくなるまで自動消灯を抑止します。再判定は最大（5 lx、設定値＋4 lx）以上になった後です。"))

        addVoiceRouteAndMuseSection(root, ::caption)
        addDaidaiSection(root, ::caption)
        uiReady = true
        renderMuseSection()

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(Button(this).apply {
            text = "接続テスト"
            setOnClickListener { test() }
        })
        buttons.addView(Button(this).apply {
            text = "保存して戻る"
            setOnClickListener { save() }
        })
        buttons.addView(Button(this).apply {
            text = "戻る"
            setOnClickListener { finish() }
        })
        root.addView(buttons)
        result = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
        }
        root.addView(result)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    /** 「だいだい連携」の節(設計書 §8)。 */
    private fun addDaidaiSection(root: LinearLayout, caption: (String) -> TextView) {
        val d = settings.daidai
        fun field(initial: String, type: Int) = EditText(this).apply {
            setText(initial)
            inputType = type
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        root.addView(caption("── だいだい連携 ──").apply { textSize = 16f; setTextColor(Color.WHITE) })
        root.addView(caption("ブリッジの URL(bridge 経路のみ。経路によらない停止は上の「音声は無効」)"))
        bridgeUrl = field(d.url, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            .apply { hint = "http://192.168.0.132:8800" }
        root.addView(bridgeUrl, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(caption("ブリッジ専用のトークン(キオスクのトークンとは別の値)"))
        bridgeToken = field(d.token, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            // setSingleLine は変換を上書きするので、パスワードのマスクを最後に指定する。
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        root.addView(bridgeToken, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        bridgeTestButton = Button(this).apply {
            text = "ブリッジの接続テスト"
            setOnClickListener { testBridge() }
        }
        root.addView(bridgeTestButton)
        bridgeResult = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
        }
        root.addView(bridgeResult)
        autoSwitch = CheckBox(this).apply {
            text = "だいだいの通知で自動的にだいだい画面へ切り替える"
            setTextColor(Color.WHITE)
            isChecked = d.autoSwitch
        }
        root.addView(autoSwitch)
        root.addView(caption("暗さの閾値(0〜${Settings.MAX_GATE_DARK_LUX.toInt()} lx。これ以下が続くと自動切替しない)"))
        gateLux = field(d.gateDarkLux.toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        root.addView(gateLux, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(caption("暗闇の継続秒数(0〜${Settings.MAX_GATE_DARK_SECONDS})"))
        gateSeconds = field(d.gateDarkSeconds.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(gateSeconds, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        autoListen = CheckBox(this).apply {
            text = "自動で切り替えたときも話を聞く(マイクを開く)"
            setTextColor(Color.WHITE)
            isChecked = d.autoListen
        }
        root.addView(autoListen)
        root.addView(caption("だいだい画面の無操作秒数(${Settings.MIN_IDLE_SECONDS}〜${Settings.MAX_IDLE_SECONDS}。過ぎると操作盤へ戻る)"))
        daidaiIdle = field(d.idleSeconds.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(daidaiIdle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        autoSwitchStatus = caption("")
        root.addView(autoSwitchStatus)
    }

    private fun nowSec(): Long = testNowEpochSec?.invoke() ?: (System.currentTimeMillis() / 1000L)

    private fun selectedRoute(): VoiceRoute = when {
        !::routeGroup.isInitialized -> settings.voiceRoute
        routeGroup.checkedRadioButtonId == routeMuse.id -> VoiceRoute.MUSE
        routeGroup.checkedRadioButtonId == routeBridge.id -> VoiceRoute.BRIDGE
        else -> VoiceRoute.OFF
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun addVoiceRouteAndMuseSection(root: LinearLayout, caption: (String) -> TextView) {
        btNameGuard = MuseAppServices.btNameGuard(applicationContext)
        museStore = testMuseStoreFactory?.invoke(this)
            ?: MuseAppServices.store(applicationContext)
        val injectedKeeper = testMuseTokenKeeperFactory?.invoke(museStore, { settings.voiceRoute }) {
            runOnUiThread { if (uiReady) renderMuseSection() }
        }
        if (injectedKeeper != null) {
            sharedTokenKeeper = false
            museTokenKeeper = injectedKeeper
        } else {
            sharedTokenKeeper = true
            museTokenKeeper = MuseAppServices.tokenKeeper(applicationContext)
            museTokenKeeper.addStateListener(museStateListener)
        }
        musePairing = testMusePairingFactory?.invoke(
            museStore,
            { selectedRoute() },
            { runOnUiThread { if (uiReady) renderMuseSection() } },
            { reason -> runOnUiThread { onPairingEnded(reason) } },
        ) ?: AndroidMusePairingController(
            context = applicationContext,
            store = museStore,
            btNameGuard = btNameGuard,
            routeProvider = { selectedRoute() },
            onUiStateChanged = { runOnUiThread { if (uiReady) renderMuseSection() } },
            onEnded = { reason -> runOnUiThread { onPairingEnded(reason) } },
            nowEpochSec = { nowSec() },
        )

        root.addView(caption("── 音声の経路 ──").apply { textSize = 16f; setTextColor(Color.WHITE) })
        routeMuse = RadioButton(this).apply {
            id = View.generateViewId()
            text = MuseText.ROUTE_MUSE_LABEL
            setTextColor(Color.WHITE)
        }
        routeBridge = RadioButton(this).apply {
            id = View.generateViewId()
            text = MuseText.ROUTE_BRIDGE_LABEL
            setTextColor(Color.WHITE)
        }
        routeOff = RadioButton(this).apply {
            id = View.generateViewId()
            text = MuseText.ROUTE_OFF_LABEL
            setTextColor(Color.WHITE)
        }
        routeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(routeMuse)
            addView(routeBridge)
            addView(routeOff)
            check(
                when (settings.voiceRoute) {
                    VoiceRoute.MUSE -> routeMuse.id
                    VoiceRoute.BRIDGE -> routeBridge.id
                    VoiceRoute.OFF -> routeOff.id
                }
            )
            setOnCheckedChangeListener { _, _ ->
                if (selectedRoute() != VoiceRoute.MUSE && musePairing.isActive) {
                    musePairing.stop(PairingEndReason.Cancelled)
                }
                if (uiReady) renderMuseSection()
            }
        }
        root.addView(routeGroup)

        root.addView(caption("── Muse 直結 ──").apply { textSize = 16f; setTextColor(Color.WHITE) })
        museStateText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
        }
        root.addView(museStateText)
        museMessageText = TextView(this).apply {
            setTextColor(Color.rgb(255, 193, 7))
            textSize = 14f
        }
        root.addView(museMessageText)

        musePairButton = Button(this).apply {
            text = "ペアリング開始"
            setOnClickListener { onMusePairButtonClicked() }
        }
        root.addView(musePairButton)

        val unpairRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        museUnpairButton = Button(this).apply {
            text = "解除"
            setOnClickListener {
                unpairConfirming = true
                renderMuseSection()
            }
        }
        museUnpairConfirmButton = Button(this).apply {
            text = "本当に解除する"
            setOnClickListener {
                unpairConfirming = false
                musePairing.stop(PairingEndReason.Cancelled)
                museStore.clearAll()
                museMessageText.text = MuseText.UNPAIR_AFTER_NOTICE
                renderMuseSection()
            }
        }
        museUnpairCancelButton = Button(this).apply {
            text = "キャンセル"
            setOnClickListener {
                unpairConfirming = false
                renderMuseSection()
            }
        }
        unpairRow.addView(museUnpairButton)
        unpairRow.addView(museUnpairConfirmButton)
        unpairRow.addView(museUnpairCancelButton)
        root.addView(unpairRow)

        museSecurityNote = caption(MuseText.SECURITY_LIMIT_NOTE)
        root.addView(museSecurityNote)
    }

    private fun onMusePairButtonClicked() {
        unpairConfirming = false
        if (musePairing.isActive) {
            musePairing.stop(PairingEndReason.Cancelled)
            renderMuseSection()
            return
        }
        if (selectedRoute() != VoiceRoute.MUSE) return
        when (musePairing.start()) {
            PairingStartResult.Started -> museMessageText.text = ""
            PairingStartResult.RouteNotMuse -> Unit
            PairingStartResult.MissingSdkToken -> museMessageText.text = MuseText.STATE_UNREGISTERED
            PairingStartResult.BluetoothPermissionRequired -> {
                museMessageText.text = MuseText.BT_PERMISSION_REQUIRED
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    requestPermissions(
                        arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT),
                        REQ_BLE_PERMS,
                    )
                }
            }
            PairingStartResult.BluetoothDisabled -> museMessageText.text = MuseText.BT_DISABLED
            PairingStartResult.Unavailable -> museMessageText.text = MuseText.BT_UNAVAILABLE
        }
        renderMuseSection()
    }

    private fun onPairingEnded(reason: PairingEndReason) {
        when (reason) {
            PairingEndReason.Completed -> {
                museMessageText.text = MuseText.PAIRING_COMPLETED_NOTICE
                museStore.loadPairing()?.let { museTokenKeeper.requestPostConfirmRefresh(it.pairingId) }
            }
            PairingEndReason.Timeout -> museMessageText.text = MuseText.PAIRING_TIMEOUT
            PairingEndReason.Cancelled -> Unit
            PairingEndReason.SecondDeviceAbort -> museMessageText.text = MuseText.ABORT_SECOND_DEVICE
            PairingEndReason.SdkTokenLeakAbort -> museMessageText.text = MuseText.ABORT_SDK_TOKEN_LEAK
            is PairingEndReason.AdvertiseFailed -> museMessageText.text = "${MuseText.ADV_FAILED_PREFIX} (code=${reason.errorCode})"
            PairingEndReason.BluetoothDisabled -> museMessageText.text = MuseText.BT_DISABLED
        }
        if (uiReady) renderMuseSection()
    }

    private fun renderMuseSection() {
        val route = selectedRoute()
        val isMuse = route == VoiceRoute.MUSE
        val isBridge = route == VoiceRoute.BRIDGE
        bridgeTestButton.isEnabled = isBridge

        val pairUi = musePairing.currentState
        if (pairUi is PairingUiState.Advertising) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val mins = pairUi.remainingSec / 60
            val secs = pairUi.remainingSec % 60
            val warn = if (pairUi.connectedCount >= 2) "\n${MuseText.OTHER_DEVICE_CONNECTED}" else ""
            museStateText.text = "${MuseText.STATE_ADVERTISING} / 広告名: ${pairUi.bleName} / 残り ${mins}:${"%02d".format(secs)} / 接続機器数: ${pairUi.connectedCount}\n${MuseText.ADVERTISING_GUIDE}$warn"
            musePairButton.text = "受付を停止"
            musePairButton.isEnabled = true
            museUnpairButton.visibility = View.GONE
            museUnpairConfirmButton.visibility = View.GONE
            museUnpairCancelButton.visibility = View.GONE
            return
        }

        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        musePairButton.text = "ペアリング開始"
        val st = museStore.state(nowSec())
        when (st) {
            MuseStoreState.Unregistered -> {
                museStateText.text = MuseText.STATE_UNREGISTERED
                musePairButton.isEnabled = false
                unpairConfirming = false
                museUnpairButton.visibility = View.GONE
                museUnpairConfirmButton.visibility = View.GONE
                museUnpairCancelButton.visibility = View.GONE
            }
            is MuseStoreState.TokenRegistered -> {
                museStateText.text = "${MuseText.STATE_TOKEN_REGISTERED}（指紋: ${st.fingerprint}）"
                musePairButton.isEnabled = isMuse
                updateUnpairButtons(showUnpair = true)
            }
            is MuseStoreState.Connected -> {
                val fp = st.fingerprint?.let { "（指紋: $it）" } ?: ""
                val vmLabel = MuseText.displayableVmName(st.pairing.vmName)?.let { "\n接続先 VM: $it" } ?: ""
                museStateText.text = "${MuseText.STATE_CONNECTED}$fp$vmLabel\n${MuseText.DEVICE_LIST_NOTE}"
                musePairButton.isEnabled = isMuse
                updateUnpairButtons(showUnpair = true)
            }
            is MuseStoreState.Invalidated -> {
                val detail = if (st.within24hOfConfirm) MuseText.GUIDE_INVALIDATED_24H else MuseText.GUIDE_INVALIDATED
                museStateText.text = "${MuseText.STATE_INVALIDATED}\n$detail"
                musePairButton.isEnabled = isMuse
                updateUnpairButtons(showUnpair = true)
            }
        }
    }

    private fun updateUnpairButtons(showUnpair: Boolean) {
        if (!showUnpair) {
            museUnpairButton.visibility = View.GONE
            museUnpairConfirmButton.visibility = View.GONE
            museUnpairCancelButton.visibility = View.GONE
        } else if (unpairConfirming) {
            museUnpairButton.visibility = View.GONE
            museUnpairConfirmButton.visibility = View.VISIBLE
            museUnpairCancelButton.visibility = View.VISIBLE
        } else {
            museUnpairButton.visibility = View.VISIBLE
            museUnpairConfirmButton.visibility = View.GONE
            museUnpairCancelButton.visibility = View.GONE
        }
    }

    /** 画面 B に入れるのは、ブリッジの URL とトークンが両方入っているときだけ。接続テストは別スレッドで `GET /v1/health`。 */
    private fun testBridge() {
        if (selectedRoute() != VoiceRoute.BRIDGE) return
        val u = Settings.normalizeDaidaiUrl(bridgeUrl.text.toString())
        val t = bridgeToken.text.toString().trim()
        val problem = when {
            u.isEmpty() -> "ブリッジの URL を入れる"
            else -> Settings.validateDaidaiUrl(u)
                ?: if (t.isEmpty()) "ブリッジのトークンを入れる" else Settings.validateDaidaiToken(t, token.text.toString())
        }
        if (problem != null) {
            bridgeResult.text = problem
            return
        }
        bridgeResult.text = "接続中…"
        // 送るのはブリッジ専用のトークンだけ(panel のトークンは渡さない)。結果は原因の分類だけを出す
        Thread {
            val msg = BridgeHealth(u, t).check().message
            runOnUiThread { bridgeResult.text = msg }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        autoSwitchStatus.text = "直近の自動切替の判定: ${AutoSwitchDiagnostics.line}"
        sensorStatus.text = light.name?.let { "照度センサー: $it / 値を待機中" } ?: "照度センサー: 利用不可"
        light.start()
        if (sharedTokenKeeper) {
            MuseAppServices.acquireKeeper(this, applicationContext, settings.voiceRoute == VoiceRoute.MUSE)
        }
        if (::musePairing.isInitialized) {
            btNameGuard.restoreIfNeeded(isPairingActive = musePairing.isActive)
            Thread {
                val res = museStore.importPendingSdkToken()
                if (res !is SdkTokenImportResult.NoPendingFile) {
                    runOnUiThread {
                        if (uiReady) {
                            museMessageText.text = when (res) {
                                is SdkTokenImportResult.Imported -> ""
                                is SdkTokenImportResult.Failed -> MuseText.importFailureMessage(res.reason)
                                SdkTokenImportResult.NoPendingFile -> ""
                            }
                            renderMuseSection()
                        }
                    }
                }
            }.start()
            renderMuseSection()
        }
    }

    override fun onPause() {
        if (sharedTokenKeeper) {
            MuseAppServices.releaseKeeper(this)
        }
        if (::musePairing.isInitialized) {
            musePairing.stop(PairingEndReason.Cancelled)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        light.stop()
        super.onPause()
    }

    override fun onDestroy() {
        uiReady = false
        if (::musePairing.isInitialized) {
            musePairing.stop(PairingEndReason.Cancelled)
        }
        if (::museTokenKeeper.isInitialized) {
            if (sharedTokenKeeper) {
                museTokenKeeper.removeStateListener(museStateListener)
            } else {
                museTokenKeeper.shutdown()
            }
        }
        super.onDestroy()
    }

    private fun test() {
        val u = url.text.toString()
        val t = token.text.toString()
        Settings.validate(u, t)?.let {
            result.text = it
            return
        }
        result.text = "接続中…"
        Thread {
            val msg = try {
                val s = KioskClient(u, t.trim()).status()
                "OK: ${s.host} / ${s.currentScreen?.title ?: "-"}"
            } catch (e: Exception) {
                "NG: " + KioskSync.describe(e)
            }
            runOnUiThread { result.text = msg }
        }.start()
    }

    private fun save() {
        val u = url.text.toString()
        val t = token.text.toString()
        Settings.validate(u, t)?.let {
            result.text = it
            return
        }
        val minutes = Settings.parseSleepMinutes(sleep.text.toString()) ?: run {
            result.text = "時計表示までの分は 0〜${Settings.MAX_SLEEP_MINUTES} の整数"
            return
        }
        val threshold = Settings.parseDarkLux(darkLux.text.toString()) ?: run {
            result.text = "暗闇の照度は 0〜100 lx の数値"
            return
        }
        val gateThreshold = Settings.parseGateDarkLux(gateLux.text.toString()) ?: run {
            result.text = "自動切替の暗さの閾値は 0〜${Settings.MAX_GATE_DARK_LUX.toInt()} lx の数値"
            return
        }
        val gateSecs = Settings.parseGateDarkSeconds(gateSeconds.text.toString()) ?: run {
            result.text = "暗闇の継続秒数は 0〜${Settings.MAX_GATE_DARK_SECONDS} の整数"
            return
        }
        val idleSecs = Settings.parseIdleSeconds(daidaiIdle.text.toString()) ?: run {
            result.text = "だいだい画面の無操作秒数は ${Settings.MIN_IDLE_SECONDS}〜${Settings.MAX_IDLE_SECONDS} の整数"
            return
        }
        val daidai = DaidaiSettings(
            url = Settings.normalizeDaidaiUrl(bridgeUrl.text.toString()),
            token = bridgeToken.text.toString().trim(),
            autoSwitch = autoSwitch.isChecked,
            gateDarkLux = gateThreshold,
            gateDarkSeconds = gateSecs,
            autoListen = autoListen.isChecked,
            idleSeconds = idleSecs,
        )
        try {
            settings.save(PanelSettings(u.trim(), t.trim(), minutes, autoBrightness.isChecked, darkOff.isChecked, threshold, daidai, selectedRoute()))
        } catch (e: IllegalArgumentException) {
            // 範囲外・不正な URL・panel と同じブリッジのトークンは保存されない(メッセージにトークンの値は含まれない)
            result.text = e.message ?: "保存できない設定"
            return
        }
        finish()
    }

    companion object {
        private const val REQ_BLE_PERMS = 1001
        internal var testMuseStoreFactory: ((android.content.Context) -> MuseStore)? = null
        internal var testMuseTokenKeeperFactory: ((MuseStore, () -> VoiceRoute, () -> Unit) -> MuseTokenKeeper)? = null
        internal var testMusePairingFactory: ((MuseStore, () -> VoiceRoute, (PairingUiState) -> Unit, (PairingEndReason) -> Unit) -> MusePairingController)? = null
        internal var testNowEpochSec: (() -> Long)? = null
    }
}
