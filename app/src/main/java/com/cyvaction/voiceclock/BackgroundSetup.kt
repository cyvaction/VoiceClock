package com.cyvaction.voiceclock

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect

private fun Context.openSettings(vararg options: Intent) {
    for (intent in options) {
        try {
            startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
            // Settings components differ between system versions.
        } catch (_: SecurityException) {
            // Some vendor components are only available to system apps.
        }
    }
    Toast.makeText(this, "无法直接打开，请在系统设置中搜索对应选项", Toast.LENGTH_LONG).show()
}

@Composable
internal fun BackgroundSetupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val huawei = listOf(Build.MANUFACTURER, Build.BRAND).any {
        it.equals("huawei", ignoreCase = true) || it.equals("honor", ignoreCase = true)
    }
    val packageUri = "package:${context.packageName}".toUri()
    val power = context.getSystemService(PowerManager::class.java)
    var exempt by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }
    LifecycleResumeEffect(Unit) {
        exempt = power.isIgnoringBatteryOptimizations(context.packageName)
        onPauseOrDispose { }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("后台运行设置") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (huawei) {
                    Text("启动管理", style = MaterialTheme.typography.titleSmall)
                    Text("进入“耗电详情 → 启动管理”，关闭自动管理，允许自启动、关联启动和后台活动。若找不到入口，可在系统设置中搜索“应用启动管理”。")
                    Button(
                        onClick = {
                            // Huawei's startup manager itself requires a privileged permission.
                            context.openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("打开应用信息") }
                }
                Text("电池优化", style = MaterialTheme.typography.titleSmall)
                if (exempt) {
                    Text("语音时钟已获准忽略电池优化。", color = MaterialTheme.colorScheme.primary)
                } else {
                    Text("允许语音时钟忽略电池优化，可减少熄屏后的提醒延迟，可能增加耗电。")
                    Button(
                        onClick = {
                            context.openSettings(
                                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri),
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("申请忽略电池优化") }
                }
                if (huawei) {
                    Text("锁定最近任务", style = MaterialTheme.typography.titleSmall)
                    Text("打开最近任务，下拉语音时钟卡片，确认出现锁图标。平时返回桌面即可，划掉卡片可能停止报时。")
                }
                Text("可从“更多操作 → 后台运行设置”再次进入。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}
