package com.example.kennys_dokidoki_wallpaper

enum class WallpaperActiveState {
    ACTIVE,
    INACTIVE
}

enum class PickerSupport {
    AVAILABLE,
    UNAVAILABLE
}

enum class PromptStatus {
    PENDING,
    SHOWN
}

enum class ServiceState {
    ENABLED,
    DISABLED
}

/**
 * ライブ壁紙の登録は、通常のアプリからは勝手に切り替えられない。
 * いまホームの壁紙がこのアプリでなければ、起動の最初の画面で尋ねる。
 * 以前聞いたかどうかは見ない。再インストールでデータが残っても同じ。
 */
object WallpaperSetupPolicy {
    const val TITLE = "ライブ壁紙にしますか？"
    const val MESSAGE =
        "このアプリをホーム画面の壁紙として使うには、システムの壁紙設定で一度選ぶ必要がある。今設定する？"
    const val POSITIVE = "設定する"
    const val NEGATIVE = "あとで"
    const val UNSUPPORTED_PICKER_MSG = "この端末ではライブ壁紙ピッカーを開けません。"

    fun shouldPrompt(alreadyActive: Boolean, askedThisSession: Boolean = false): Boolean =
        !alreadyActive && !askedThisSession

    /** ライブ壁紙ピッカーが存在する端末でのみ起動案内を出す */
    fun shouldOfferSetup(
        active: WallpaperActiveState,
        status: PromptStatus,
        picker: PickerSupport
    ): Boolean {
        if (picker == PickerSupport.UNAVAILABLE) {
            return false
        }
        return active == WallpaperActiveState.INACTIVE && status == PromptStatus.PENDING
    }

    /** ロック画面操作案内はライブ壁紙対応端末で1セッション1回だけ出す */
    fun shouldOfferLockHelp(
        service: ServiceState,
        status: PromptStatus,
        picker: PickerSupport
    ): Boolean {
        if (picker == PickerSupport.UNAVAILABLE) {
            return false
        }
        return service == ServiceState.DISABLED && status == PromptStatus.PENDING
    }

    fun isOurWallpaper(
        servicePackage: String?,
        serviceClass: String?,
        appPackage: String,
        expectedClass: String
    ): Boolean {
        if (servicePackage.isNullOrBlank() || serviceClass.isNullOrBlank()) {
            return false
        }
        if (servicePackage != appPackage) {
            return false
        }
        val expectedSimple = expectedClass.substringAfterLast('.')
        return serviceClass == expectedClass ||
            serviceClass.endsWith(".$expectedSimple") ||
            serviceClass == expectedSimple
    }
}
