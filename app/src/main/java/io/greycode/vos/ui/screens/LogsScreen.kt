package io.greycode.vos.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.LogFileItem
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.ChoiceChip
import io.greycode.vos.ui.components.EmptyStateCard
import io.greycode.vos.ui.components.IconBtn
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import kotlinx.coroutines.launch

/**
 * In-app logs & diagnostics viewer inspired by Droidmony's LogsPage.
 * Inspect live boot console, kmsg, engine logs, tombstones and ANRs, filter text,
 * copy to clipboard, or export everything into one compact .zip.
 */
@Composable
fun LogsScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    val v = vms.firstOrNull { it.id == id } ?: return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<LogFileItem>>(emptyList()) }
    var selected by remember { mutableStateOf<LogFileItem?>(null) }
    var content by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }

    fun reload() {
        scope.launch {
            val list = vm.listMachineLogs(id)
            items = list
            val pick = selected?.let { cur -> list.firstOrNull { it.label == cur.label && it.group == cur.group } }
                ?: list.firstOrNull()
            selected = pick
            content = pick?.let { vm.readLogFile(it) }.orEmpty()
        }
    }

    LaunchedEffect(id) { reload() }

    val filtered = remember(content, query) {
        val q = query.trim()
        if (q.isEmpty()) content
        else content.lineSequence().filter { it.contains(q, ignoreCase = true) }.joinToString("\n")
            .ifEmpty { "(No lines matching \"$q\")" }
    }

    Column(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                BackBar(title = "Logs", trailing = v.name) { nav.popBackStack() }
            }
            IconBtn(NbIcons.Refresh, Nb.Text2) { reload() }
            IconBtn(NbIcons.Share, Nb.Accent) { vm.exportDiagnostics() }
        }

        if (items.isEmpty()) {
            EmptyStateCard(
                icon = NbIcons.Text,
                title = "No logs recorded yet",
                subtitle = "Start ${v.name} once to collect boot, kernel, engine and crash logs.",
                actionLabel = "Export diagnostics zip",
                onAction = { vm.exportDiagnostics() },
            )
            return@Column
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items.forEach { item ->
                val isSel = selected?.label == item.label && selected?.group == item.group
                ChoiceChip(
                    label = "${item.group}: ${item.label}",
                    selected = isSel,
                    isMono = true,
                    onClick = {
                        selected = item
                        scope.launch { content = vm.readLogFile(item) }
                    },
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text("Filter lines…", style = ui(Nb.T13, 400, Nb.Text4))
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = mono(Nb.T12_5, 400, Nb.Text),
                    cursorBrush = SolidColor(Nb.Accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                PillButton("Clear", Nb.Surface3, Nb.Text2) { query = "" }
            }
            PillButton("Copy", Nb.AccentContainer, Nb.Accent) {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText(selected?.label ?: "vos-log", filtered))
                vm.showToast("Log copied")
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(Nb.R20))
                .background(Nb.Console)
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(14.dp),
        ) {
            Text(
                filtered.ifEmpty { "(Empty log)" },
                style = mono(Nb.T11_5, 400, Nb.ConsoleText).copy(lineHeight = Nb.T11_5 * 1.45),
            )
        }
    }
}
