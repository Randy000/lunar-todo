package com.randy.todo.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.randy.todo.core.*

/** 建议加到「我的一天」：以前加进去没做完的、三天内到期的。加一条少一条，不关 */
@Composable fun ColumnScope.SuggestSheet() {
    val ui = LocalUi.current
    val st by ui.engine.state.collectAsStateWithLifecycle()
    val lens = remember(st.data, st.today) { ui.lens } ?: return
    val groups = lens.suggestions()
    SheetTitle("建议加到「我的一天」")
    if (groups.isEmpty()) Box(Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) { Txt("暂时没有建议", color = C.muted) }
    LazyColumn(Modifier.weight(1f, fill = false)) {
        for (g in groups) {
            item(g.key) { GroupHead(g.name, "", g.tasks.size, C.text, Modifier.padding(start = 8.dp)) }
            items(g.tasks, key = { "${g.key}:${it.id}" }) { t ->
                Row(Modifier.animateItem().fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                        Txt(t.title, color = if (t.urgent) C.danger else C.text)
                        Txt(lens.data.listName(t.listId) + (t.due?.let { " · ${relDay(it, lens.today)}（${Lunar.tag(it).text}）" } ?: ""), T.small, C.muted)
                    }
                    IconBtn(Ic.plus, "加到我的一天", color = C.accent, size = 48.dp) { ui.patch(t.id, "my_day" to true) }
                }
            }
        }
    }
}
