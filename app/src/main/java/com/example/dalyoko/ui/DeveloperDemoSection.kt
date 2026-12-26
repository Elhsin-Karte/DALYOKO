package com.example.dalyoko.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.AgentStep
import com.example.dalyoko.harness.AgentStepKind
import com.example.dalyoko.harness.AgentStopReason
import com.example.dalyoko.harness.demoAgentEngine
import kotlinx.coroutines.launch

@Composable
fun DeveloperDemoSection() {
    val scope = rememberCoroutineScope()
    var steps by remember { mutableStateOf<List<AgentStep>>(emptyList()) }
    var finalAnswer by remember { mutableStateOf<String?>(null) }
    var stopReason by remember { mutableStateOf<AgentStopReason?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "本地演示只使用假模型和 demo_echo 工具，不访问网络。",
            style = MaterialTheme.typography.bodySmall,
        )
        Button(
            onClick = {
                scope.launch {
                    val result = demoAgentEngine().run(
                        listOf(AgentMessage(AgentRole.USER, "运行骨架演示")),
                    )
                    steps = result.steps
                    finalAnswer = result.finalAnswer
                    stopReason = result.stopReason
                }
            },
        ) {
            Text("运行骨架演示")
        }
        stopReason?.let {
            Text("状态：${it.name}", style = MaterialTheme.typography.bodySmall)
        }
        finalAnswer?.let {
            Text("最终回答：$it", style = MaterialTheme.typography.bodyMedium)
        }
        steps.forEach { step ->
            Text(
                "${stepLabel(step.kind)} · ${step.title}",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(step.detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun stepLabel(kind: AgentStepKind): String = when (kind) {
    AgentStepKind.MODEL -> "模型"
    AgentStepKind.TOOL_CALL -> "工具调用"
    AgentStepKind.APPROVAL -> "审批"
    AgentStepKind.TOOL_RESULT -> "工具结果"
    AgentStepKind.FINAL -> "最终"
    AgentStepKind.ERROR -> "错误"
}
