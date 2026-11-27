package com.cyz.wxyd

/**
 * 原生 ↔ H5 共享状态（JS 桥 WxydNative 的数据源）。
 * UpdateChecker 写入下载进度，MainActivity 的 JavascriptInterface 读取给 H5。
 */
object NativeUpdateState {
    /** 下载进度：-1=无下载进行中；0..100=百分比 */
    @Volatile var downloadProgress: Int = -1
    /** 正在下载的版本名（H5 展示用），空串=无 */
    @Volatile var downloadingVersion: String = ""
    /** 下载暂停原因（DownloadManager COLUMN_REASON 原值）；0=非暂停态 */
    @Volatile var pausedReason: Int = 0
}
