// Fixed user-facing Japanese strings for Muse Direct (docs/muse-direct/design.md §4.3, §5.8, §7, §14).
package io.github.ysogabe.miharashi.panel.muse

enum class MuseGuideKind {
    UNREGISTERED,
    INVALIDATED,
    INVALIDATED_24H,
    ROUTE_OFF,
}

enum class MuseErrorKind {
    NETWORK,
    VM_WAKE,
    DISCONNECTED,
    INVALIDATED,
    INVALIDATED_24H,
}

object MuseText {
    // 画面 B / VoiceAvailability / エラー
    const val GUIDE_UNREGISTERED = "設定で Muse とつないでください"
    const val GUIDE_INVALIDATED = "設定で Muse とつなぎ直してください"
    const val GUIDE_INVALIDATED_24H = "ほかの機器がトークンを使った可能性があります。Muse アプリで操作盤を削除し、SDK トークンを発行し直してください"
    const val GUIDE_ROUTE_OFF = "音声は無効です"
    const val ERR_NETWORK = "だいだいに届きません。ネットワークを確かめてください"
    const val ERR_VM_WAKE = "だいだいが起動しません。少し待って、もう一度試してください"
    const val ERR_DISCONNECTED = "通話が切れました。タップでやり直せます"
    const val BRAIN_NOTICE_MUSE = "だいだい(Meta のクラウド)に送ります"
    const val BRAIN_NAME_MUSE = "だいだい・クラウド"
    const val STATE_CONNECTING = "接続中"
    const val STATE_WAKING_VM = "だいだいを起こしています"

    // 設定画面: 音声経路
    const val ROUTE_MUSE_LABEL = "Muse 直結（音声が Meta のクラウドへ出ます）"
    const val ROUTE_BRIDGE_LABEL = "ホスト側ブリッジ（LAN 内）"
    const val ROUTE_OFF_LABEL = "音声は無効"

    // 設定画面: Muse 直結の 5 状態
    const val STATE_UNREGISTERED = "未登録"
    const val STATE_TOKEN_REGISTERED = "トークン登録済み"
    const val STATE_ADVERTISING = "受付中"
    const val STATE_CONNECTED = "接続済み"
    const val STATE_INVALIDATED = "無効"

    // 設定画面: ペアリング案内・エラー
    const val BT_DISABLED = "Bluetooth を入れてください"
    const val BT_UNAVAILABLE = "この端末では BLE ペアリングを使えません"
    const val BT_PERMISSION_REQUIRED = "Bluetooth の権限を許可してください"
    const val ADV_FAILED_PREFIX = "BLE 広告を開始できませんでした"
    const val OTHER_DEVICE_CONNECTED = "自分のスマホのほかに、機器がつないできています"
    const val ABORT_SECOND_DEVICE = "別の機器が接続しようとしました"
    const val ABORT_SDK_TOKEN_LEAK = "SDK トークンが渡ったおそれがあります。発行し直してください"
    const val PAIRING_TIMEOUT = "ペアリング受付時間（3 分）が終了しました"
    const val ADVERTISING_GUIDE = "スマホの Muse アプリで「＋」から上の名前を選び、Wi-Fi は Use current connection を選んでください。"
    const val DEVICE_LIST_NOTE = "※ 常時接続しないため、スマホの Muse アプリの「デバイス」一覧には表示されません（画面 B を開いたときだけ接続します）。"
    const val PAIRING_COMPLETED_NOTICE = "ペアリングが完了し、接続済みになりました。操作盤から左へスワイプするとだいだいと話せます。"
    const val UNPAIR_AFTER_NOTICE = "端末の保存と鍵を消しました。緊急停止・無効化は gadgets.muse.ai/settings/sdk-tokens で SDK トークンを失効・再発行してください。"
    const val SECURITY_LIMIT_NOTE = "トークンは Keystore で暗号化保存しますが、デバッグビルドのためネットワーク ADB につなげる人からは守れません。導入後は ADB を閉じてください。"

    private val UUID_LIKE_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    fun importFailureMessage(reason: ImportFailure): String = when (reason) {
        ImportFailure.NOT_REGULAR_FILE -> "SDK トークンの取り込みに失敗しました（通常のファイルではありません）。install.sh をやり直してください"
        ImportFailure.TOO_LARGE -> "SDK トークンの取り込みに失敗しました（ファイルが大きすぎます）。install.sh をやり直してください"
        ImportFailure.INVALID_FORMAT -> "SDK トークンの取り込みに失敗しました（形式が不正です）。install.sh をやり直してください"
        ImportFailure.ENCRYPT_FAILED -> "SDK トークンの取り込みに失敗しました（暗号化に失敗しました）。install.sh をやり直してください"
    }

    /** M0 実測: /fetch_vms の vm_name は UUID 文字列だったため、UUID 形式のときは確認画面に出さない。 */
    fun displayableVmName(vmName: String): String? {
        val cleaned = MuseValidation.sanitizeVmName(vmName)
        if (cleaned.isEmpty() || UUID_LIKE_RE.matches(cleaned)) return null
        return cleaned
    }

    fun guideTitle(kind: MuseGuideKind): String = when (kind) {
        MuseGuideKind.UNREGISTERED -> GUIDE_UNREGISTERED
        MuseGuideKind.INVALIDATED -> GUIDE_INVALIDATED
        MuseGuideKind.INVALIDATED_24H -> GUIDE_INVALIDATED_24H
        MuseGuideKind.ROUTE_OFF -> GUIDE_ROUTE_OFF
    }

    fun guideBody(kind: MuseGuideKind): String = when (kind) {
        MuseGuideKind.ROUTE_OFF -> "右へスワイプして操作盤に戻り、左下の「設定」から音声の経路を変更できます"
        MuseGuideKind.UNREGISTERED,
        MuseGuideKind.INVALIDATED,
        MuseGuideKind.INVALIDATED_24H,
        -> "右へスワイプして操作盤に戻り、左下の「設定」を開いてください"
    }

    fun errorMessage(kind: MuseErrorKind): String = when (kind) {
        MuseErrorKind.NETWORK -> ERR_NETWORK
        MuseErrorKind.VM_WAKE -> ERR_VM_WAKE
        MuseErrorKind.DISCONNECTED -> ERR_DISCONNECTED
        MuseErrorKind.INVALIDATED -> GUIDE_INVALIDATED
        MuseErrorKind.INVALIDATED_24H -> GUIDE_INVALIDATED_24H
    }
}
