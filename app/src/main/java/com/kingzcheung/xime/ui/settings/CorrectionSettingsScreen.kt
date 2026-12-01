package com.kingzcheung.xime.ui.settings

import com.kingzcheung.xime.R
import com.kingzcheung.xime.i18n.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.correction.CorrectionPriors
import com.kingzcheung.xime.correction.T9CorrectionPriors
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CorrectionSettingsContent(onBack: () -> Unit) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(SettingsPreferences.isCorrectorEnabled(context)) }
    var t9Enabled by remember { mutableStateOf(SettingsPreferences.isT9CorrectorEnabled(context)) }
    var typoStats by remember { mutableStateOf(T9CorrectionPriors.personalTypoStats()) }
    var showTypoListDialog by remember { mutableStateOf(false) }
    var showClearConfirmDialog by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(tr(R.string.s_zhinengjiucuo)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = tr(R.string.s_fanhui)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                ),
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            item {
                SettingsSection(title = tr(R.string.s_gongnengkaiguan), content = {
                    SettingsToggleItem(
                        icon = Icons.Default.AutoFixHigh,
                        title = tr(R.string.s_qiyongzhinengjiucuo),
                        subtitle = tr(R.string.s_ancuoxianglinjianshi_zaihouxua_df488),
                        checked = enabled,
                        onCheckedChange = {
                            enabled = it
                            SettingsPreferences.setCorrectorEnabled(context, it)
                            CorrectionPriors.enabled = it
                        }
                    )
                    SettingsToggleItem(
                        icon = Icons.Default.AutoFixHigh,
                        title = "九键智能纠错",
                        subtitle = "交界压线邻键纠错 + 退格/重输/编辑拼音自动学习专属错题本",
                        checked = t9Enabled,
                        onCheckedChange = {
                            t9Enabled = it
                            SettingsPreferences.setT9CorrectorEnabled(context, it)
                            T9CorrectionPriors.enabled = it
                            typoStats = T9CorrectionPriors.personalTypoStats()
                        }
                    )
                    if (t9Enabled) {
                        SettingsItem(
                            icon = Icons.AutoMirrored.Filled.FormatListBulleted,
                            title = "查看九键个人错题本",
                            subtitle = "已生效 ${typoStats.first} 条 · 观察积累中 ${typoStats.second} 条（点击查看或单条删除）",
                            showArrow = true,
                            onClick = {
                                typoStats = T9CorrectionPriors.personalTypoStats()
                                showTypoListDialog = true
                            }
                        )
                        SettingsItem(
                            icon = Icons.Default.DeleteOutline,
                            title = "清空九键个人错题本",
                            subtitle = "清除全部已学习的九键专属纠错规则（需 5 秒倒计时确认）",
                            onClick = {
                                showClearConfirmDialog = true
                            }
                        )
                    }
                })
            }

            item {
                SettingsSection(title = tr(R.string.s_shuoming), content = {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = tr(R.string.s_morenzhichi_wubi86_wubipinyin_048a6),
                            style = MaterialTheme.typography.bodyMedium,
                            color = settingsSecondaryColor()
                        )
                        Text(
                            text = tr(R.string.s_jinggao1_cigongnengshiyanxingz_daa71),
                            style = MaterialTheme.typography.bodyMedium,
                            color = settingsSecondaryColor(),
                            modifier = Modifier.padding(top = 8.dp)
                        )
                        Text(
                            text = tr(R.string.s_jinggao2_buzhichirenhezidingyi_aaabd),
                            style = MaterialTheme.typography.bodyMedium,
                            color = settingsSecondaryColor(),
                            modifier = Modifier.padding(top = 8.dp)
                        )
                        Text(
                            text = tr(R.string.s_jiuzhenghouxuanbiaozhu_jiucuo_23e5d),
                            style = MaterialTheme.typography.bodyMedium,
                            color = settingsSecondaryColor(),
                            modifier = Modifier.padding(top = 8.dp)
                        )
                        Text(
                            text = tr(R.string.s_buhuizidongtihuannishurudeneir_d0291),
                            style = MaterialTheme.typography.bodyMedium,
                            color = settingsSecondaryColor(),
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                })
            }
        }
    }

    if (showTypoListDialog) {
        T9PersonalTypoListDialog(
            onDismiss = {
                typoStats = T9CorrectionPriors.personalTypoStats()
                showTypoListDialog = false
            },
            onEntryRemoved = {
                typoStats = T9CorrectionPriors.personalTypoStats()
            }
        )
    }

    if (showClearConfirmDialog) {
        T9ClearTypoConfirmDialog(
            totalCount = typoStats.first + typoStats.second,
            onDismiss = { showClearConfirmDialog = false },
            onConfirmClear = {
                T9CorrectionPriors.clearPersonalTypos()
                typoStats = T9CorrectionPriors.personalTypoStats()
                showClearConfirmDialog = false
            }
        )
    }
}

@Composable
private fun T9PersonalTypoListDialog(
    onDismiss: () -> Unit,
    onEntryRemoved: () -> Unit,
) {
    var entries by remember { mutableStateOf(T9CorrectionPriors.getPersonalTypoSnapshots()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("九键个人错题本 (${entries.size})") },
        text = {
            if (entries.isEmpty()) {
                Text(
                    text = "当前暂无记录。\n在九键打字时，退格或点「重输」后重打同一词满 2 次（或进入拼音编辑框修改上屏 1 次），会自动记录到这里。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = settingsSecondaryColor()
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(entries, key = { "${it.wrongDigits}|${it.text}" }) { item ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = item.text,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        if (item.pinyin.isNotEmpty()) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = item.pinyin,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = settingsSecondaryColor()
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                        val badgeBg = if (item.active) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant
                                        }
                                        val badgeFg = if (item.active) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(badgeBg)
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = if (item.active) "已生效" else "观察中 ${item.count}/2",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = badgeFg
                                            )
                                        }
                                    }
                                    val ignoreHint = if (item.ignored > 0) " · 忽略 ${item.ignored}/3" else ""
                                    Text(
                                        text = "错码 ${item.wrongDigits} → 正码 ${item.rightDigits} · 权重 ${item.count}$ignoreHint",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = settingsSecondaryColor(),
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        T9CorrectionPriors.removePersonalTypo(item.wrongDigits, item.text)
                                        entries = T9CorrectionPriors.getPersonalTypoSnapshots()
                                        onEntryRemoved()
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "删除此条规则",
                                        tint = settingsSecondaryColor(),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

@Composable
private fun T9ClearTypoConfirmDialog(
    totalCount: Int,
    onDismiss: () -> Unit,
    onConfirmClear: () -> Unit,
) {
    var countdown by remember { mutableIntStateOf(5) }
    LaunchedEffect(Unit) {
        while (countdown > 0) {
            delay(1000L)
            countdown--
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认清空个人错题本？") },
        text = {
            Text(
                text = "即将永久删除全部 $totalCount 条已积累的九键专属纠错规则，清空后不可恢复，需在日常使用中重新养成。",
                style = MaterialTheme.typography.bodyMedium,
                color = settingsSecondaryColor()
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirmClear,
                enabled = countdown <= 0,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                )
            ) {
                Text(if (countdown > 0) "确认清空 (${countdown}s)" else "确认清空")
            }
        }
    )
}
