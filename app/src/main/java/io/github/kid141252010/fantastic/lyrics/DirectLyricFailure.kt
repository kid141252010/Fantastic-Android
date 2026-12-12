package io.github.kid141252010.fantastic.lyrics

import java.io.IOException

/** 直连歌词链路的失败分类；诊断只消费平台、阶段与分类，不回显平台内部信息。 */
internal class DirectLyricFailure(
    val platform: String,
    val stage: String,
    val kind: Kind,
    message: String,
) : IOException(message) {
    enum class Kind { Http, Network, Business, Decode, Timeout, Oversize, Empty }
}
