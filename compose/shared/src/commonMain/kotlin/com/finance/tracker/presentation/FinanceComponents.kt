package com.finance.tracker.presentation

import androidx.compose.foundation.BorderStroke
import com.finance.tracker.core.design.GeneratedTokens
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.LocalFinanceColorRoles
import com.finance.tracker.core.design.FinanceColorRoles

/**
 * 活动描边控件的边界色：使用 outline（对白底约 4.6:1），不用近乎不可见的 outlineVariant。
 * 选中态由容器色表达，不再重复描边；禁用态保留弱化边界，避免伪装成可操作。
 */
@Composable
internal fun financeInteractiveBorder(enabled: Boolean, selected: Boolean = false): BorderStroke =
    BorderStroke(1.dp, when {
        selected -> Color.Transparent
        enabled -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.12f)
    })

@Composable
internal fun FinanceFilterBar(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    FinanceSurface(modifier = modifier) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

/** 账号/成员统一头像：首字母圆形，用于账号弹层与成员列表。 */
@Composable
internal fun MemberAvatar(email: String, modifier: Modifier = Modifier) {
    val initial = email.firstOrNull()?.uppercase() ?: "?"
    Box(
        modifier = modifier.background(GeneratedTokens.Core.Color.BrandPrimary, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(initial, color = GeneratedTokens.Core.Color.BrandOnPrimary, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
internal fun FinanceSurface(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val colors = LocalFinanceColorRoles.current
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = modifier.fillMaxWidth()
            .border(1.dp, colors.fieldBorder.copy(alpha = 0.25f), shape)
            .background(colors.surface, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

internal val FinanceColorRoles.ledgerStatusText: Color
    get() = foreground.copy(alpha = 0.16f).compositeOver(warning)

@Composable
internal fun financeAmountColor(negative: Boolean): Color {
    val colors = LocalFinanceColorRoles.current
    return if (negative) colors.danger else colors.accent
}

@Composable
internal fun FinanceAmount(
    value: String,
    modifier: Modifier = Modifier,
    negative: Boolean = value.startsWith("-"),
    textAlign: TextAlign? = null,
    color: Color = financeAmountColor(negative),
) {
    Text(
        value,
        modifier = modifier,
        color = color,
        style = LocalTextStyle.current.withTabularNumbers(),
        textAlign = textAlign,
    )
}

internal fun TextStyle.withTabularNumbers(): TextStyle = copy(fontFeatureSettings = "tnum")

@Composable
internal fun <T> FinanceDataTable(
    rows: List<T>,
    modifier: Modifier = Modifier,
    empty: @Composable () -> Unit,
    row: @Composable (T) -> Unit,
) {
    Column(modifier.fillMaxWidth().widthIn(max = 1480.dp)) {
        if (rows.isEmpty()) empty() else rows.forEach { row(it) }
    }
}

@Composable
internal fun RowScope.FinanceTableCell(
    value: String,
    weight: Float,
    header: Boolean = false,
    textAlign: TextAlign = TextAlign.Start,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = GeneratedTokens.Core.Space.Token2,
    verticalPadding: Dp = 10.dp,
) {
    Text(
        text = value,
        modifier = Modifier.weight(weight).padding(horizontal = horizontalPadding, vertical = verticalPadding).then(modifier),
        style = if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
        color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        textAlign = textAlign,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}
