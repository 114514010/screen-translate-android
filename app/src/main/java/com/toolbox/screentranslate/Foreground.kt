package com.toolbox.screentranslate

/**
 * 自身界面是否在前台。
 *
 * 悬浮层是普通 overlay 窗口，MediaProjection 会把它一起抓进画面；如果本应用自己的
 * 界面（设置页、术语表编辑页）在前台，就等于「自己翻自己」：抓到的中文界面被当成
 * 英文送进 en→zh 管线，译出乱码再画回屏幕，越叠越花。
 * 所以本应用在前台时直接跳过整帧，并清掉上一屏的译文。
 */
object Foreground {
    @Volatile
    var visible = false
}
