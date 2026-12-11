package li.lyc.lzuapp.ui.profile

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import li.lyc.lzuapp.net.DebugTls

private const val DEBUG_SAFETY_NOTICE = """
调试设置含不安全选项，仅供开发与调试使用。普通使用请保持关闭。

“全局忽略 SSL 证书验证”会跳过本 App 受控网络客户端的 HTTPS 证书链与域名校验。即使证书自签名、过期、域名不符或由攻击者伪造，也可能建立连接。校园网设备管理和宿舍电费网页保留原有的专用证书放行逻辑，不受此开关控制。

开启后，中间人可窃取或篡改密码、登录令牌、邮件、个人信息和支付数据。HTTPS 标识不再代表连接可信。请仅在自己控制的隔离测试环境中使用测试账号，不要进行真实登录、充值、缴费或出示付款码。

此设置作用于本 App 的网络客户端、地图 URLConnection 和内嵌网页；不会更改系统浏览器或外部支付 App，第三方 SDK 自行实现的证书校验也不保证受此设置控制。

默认关闭；仅在本次 App 进程中生效，重启进程或退出账号后自动关闭。关闭会取消不安全的网络请求，并清理内嵌网页的证书放行记录；相关网页需重新打开。关闭不能撤回已经泄露或提交的数据。

请在前台完整阅读至少 10 秒并滑动到底部。进入调试设置不代表自动开启任何选项；使用者应了解风险并对自己的调试操作负责。
"""

@Composable
internal fun DebugSafetyDialog(onCancel: () -> Unit, onAccept: () -> Unit) {
    var remaining by remember { mutableIntStateOf(10) }
    val scroll = rememberScrollState()
    // 与首次登录声明一致：滚动到底部才能确认。
    val reachedEnd by remember { derivedStateOf { !scroll.canScrollForward } }
    LaunchedEffect(Unit) {
        // 独立单调时钟，不依赖窗口焦点回调；倒计时本身不限制滚动阅读。
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (remaining > 0) {
            val millis = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            remaining = ((millis + 999) / 1_000).toInt()
            if (remaining == 0) break
            delay(minOf(250L, millis))
        }
        remaining = 0
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("调试安全声明", color = MaterialTheme.colorScheme.error) },
        text = {
            Column {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(scroll),
                ) {
                    Text(
                        DEBUG_SAFETY_NOTICE.trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!reachedEnd) {
                    Text(
                        "请滑动到底部阅读全文",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(
                    if (remaining > 0) "还需 $remaining 秒"
                    else if (!reachedEnd) "阅读时间已完成，请滑动到底部"
                    else "请确认已理解上述风险",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onAccept, enabled = remaining == 0 && reachedEnd) {
                Text(if (remaining > 0) "我已阅读（${remaining}s）" else "我已阅读并理解风险")
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}

@Composable
internal fun DebugSettingsContent() {
    val enabled by DebugTls.enabled.collectAsStateWithLifecycle()
    var confirmEnable by remember { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("不安全，仅供开发与调试使用", style = MaterialTheme.typography.titleMedium)
            Text(
                "默认关闭，重启 App 进程或退出账号后自动关闭。请勿使用真实账号或进行支付。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("全局忽略 SSL 证书验证", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (enabled) "已开启（不安全）" else "已关闭（验证证书）",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = { if (it) confirmEnable = true else DebugTls.setEnabled(false) },
                )
            }
            Text(
                "重启 App 进程或退出账号后自动关闭，不会保存开启状态。",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "包括受控网络客户端的 HTTPS 证书链与域名校验；校园网设备管理和宿舍电费网页保留原有专用逻辑。" +
                    "系统浏览器、外部 App 及 SDK 自行实现的证书校验不在控制范围内。" +
                    "关闭后，使用过证书放行的内嵌页面需重新打开。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (confirmEnable) {
        AlertDialog(
            onDismissRequest = { confirmEnable = false },
            title = { Text("开启不安全的 SSL 调试？") },
            text = { Text("这会允许伪造证书与域名不符的连接，密码、令牌和支付数据可能被窃取或篡改。仅限隔离测试环境使用。") },
            confirmButton = {
                TextButton(onClick = {
                    DebugTls.setEnabled(true)
                    confirmEnable = false
                }) { Text("确认开启（不安全）", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmEnable = false }) { Text("取消") } },
        )
    }
}
