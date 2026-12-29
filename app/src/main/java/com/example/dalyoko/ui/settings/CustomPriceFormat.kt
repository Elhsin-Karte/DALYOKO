package com.example.dalyoko.ui.settings

import com.example.dalyoko.data.budget.PriceCalculator
import com.example.dalyoko.data.budget.PriceRule
import java.math.BigDecimal
import java.math.RoundingMode

internal fun formatCustomRulePriceLine(r: PriceRule): String {
    val isCny = r.currency.equals("CNY", ignoreCase = true)
    val symbol = if (isCny) "¥" else if (r.currency.equals("USD", ignoreCase = true)) "$" else "${r.currency} "
    val origLine = "命中 $symbol${PriceCalculator.formatYuan(r.cacheHitMicrosPerMillion, 4)} / " +
        "未命中 $symbol${PriceCalculator.formatYuan(r.cacheMissMicrosPerMillion, 4)} / " +
        "写 $symbol${PriceCalculator.formatYuan(r.cacheWriteMicrosPerMillion, 4)} / " +
        "出 $symbol${PriceCalculator.formatYuan(r.outputMicrosPerMillion, 4)}（每百万 Token，原币 ${r.currency}）"
    if (isCny) return "$origLine · 生效 ${r.effectiveFrom}"

    val rate = runCatching { BigDecimal(r.fxRateToCny) }.getOrNull()
    val cnyLine = if (rate != null) {
        fun conv(microsPerMillion: Long): String =
            BigDecimal.valueOf(microsPerMillion).multiply(rate).divide(BigDecimal(1_000_000L), 4, RoundingMode.HALF_UP).toPlainString()
        "折合每百万 CNY：命中 ¥${conv(r.cacheHitMicrosPerMillion)} / 未命中 ¥${conv(r.cacheMissMicrosPerMillion)} / 写 ¥${conv(r.cacheWriteMicrosPerMillion)} / 出 ¥${conv(r.outputMicrosPerMillion)}"
    } else "汇率格式异常，未显示人民币折算值"
    return "$origLine\n原始价格币种 ${r.currency} · 参考汇率 ${r.fxRateToCny}（汇率日期 ${r.fxDate}，来源 ${r.fxSource}）· $cnyLine · 价格生效 ${r.effectiveFrom}"
}
