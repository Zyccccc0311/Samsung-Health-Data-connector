package com.shbridge.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Displayed when the user opens the Privacy Policy / Permission Rationale link
 * from inside Android Health Connect settings.
 */
class PermissionsRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "SH → Health Connect 隐私与权限说明",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "本应用是纯本地运行的个人健康数据桥接工具：\n\n" +
                                "1. 仅在您手动点击“同步”时，从本机 Samsung Health 读取您勾选的健康指标；\n" +
                                "2. 将读取到的数据写入本机 Android Health Connect，方便 Muse 或其他本地健康应用读取；\n" +
                                "3. 不联网、不上传任何数据到外部服务器、不收集任何分析日志。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { finish() }) {
                            Text("知道了")
                        }
                    }
                }
            }
        }
    }
}
