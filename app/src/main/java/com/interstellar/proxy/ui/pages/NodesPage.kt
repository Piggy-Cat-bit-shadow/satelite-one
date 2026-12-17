package com.interstellar.proxy.ui.pages

import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.interstellar.proxy.R
import com.interstellar.proxy.core.UrlTestDisplay
import com.interstellar.proxy.core.UrlTestResult
import com.interstellar.proxy.core.displayGroups
import com.interstellar.proxy.core.isGroupType
import com.interstellar.proxy.core.summarizeUrlTest
import com.interstellar.proxy.core.urlTestDisplay
import com.interstellar.proxy.data.SubscriptionRepository
import com.interstellar.proxy.data.config.MinimalConfigBuilder
import com.interstellar.proxy.ui.AppViewModel
import com.interstellar.proxy.ui.components.PageHeader
import com.interstellar.proxy.ui.components.SegmentedControl
import com.interstellar.proxy.ui.components.glassSurface
import com.interstellar.proxy.ui.components.pressableClick
import com.interstellar.proxy.ui.localizedGroupName
import com.interstellar.proxy.ui.theme.LocalInterstellarColors

private data class NodeEntry(
    val tag: String,
    val type: String,
    val delay: Int = 0,
    val testedAt: Long = 0,
    val title: String? = null,
    /** Source subscription name in mix mode; null otherwise. */
    val source: String? = null,
    /** Full node model when the tag maps into the stored pool. */
    val node: com.interstellar.proxy.data.model.ProxyNode? = null,
) {
    val label: String get() = title ?: tag
}

private fun isGroupItem(item: NodeEntry): Boolean {
    // libbox reports group types lowercase
    return item.tag == MinimalConfigBuilder.AUTO_TAG || isGroupType(item.type)
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun NodesPage(viewModel: AppViewModel) {
    val colors = LocalInterstellarColors.current
    val liveGroups by viewModel.groups.collectAsState()
    val staticGroups by viewModel.staticGroups.collectAsState()
    // 分组结构以磁盘上的 active.json 为基底(内核无关,切订阅立即生效、
    // 内核死掉/重启中也不会失真);内核快照补齐文件里不可能有的成员:
    // 由 provider 在运行时发布、渲染为 "<provider>/<node>" 的节点,以及
    // provider 文档自带的分组。投影同时把每个成员的完整测速结果(延迟+完成时间)
    // 叠加到静态成员上,不再出现"延迟来自缓存、时间来自静态项"的跨结果拼接。
    val urlTestResults by viewModel.urlTestResults.collectAsState()
    val groups = remember(staticGroups, liveGroups, urlTestResults) {
        displayGroups(staticGroups, liveGroups, urlTestResults)
    }
    val liveSelectedByTag = remember(liveGroups) {
        liveGroups.mapNotNull { g -> g.selected?.takeIf { it.isNotBlank() }?.let { g.tag to it } }.toMap()
    }
    val testing by viewModel.testing.collectAsState()
    val message by viewModel.message.collectAsState()
    val subscriptions by viewModel.subscriptions.collectAsState()
    val activeId by viewModel.activeSubscriptionId.collectAsState()
    val mixEnabled by viewModel.mixEnabled.collectAsState()
    val mixIds by viewModel.mixSubscriptionIds.collectAsState()
    val storedSelected by viewModel.selectedOutboundTag.collectAsState()
    val gridView by viewModel.nodesGridView.collectAsState()
    var sortMode by rememberSaveable { mutableStateOf(0) } // 0 延迟 1 名称
    var detailItem by remember { mutableStateOf<NodeEntry?>(null) }
    // group tabs: live groups from the core (mihomo raw configs carry their
    // own proxy-groups; rewritten configs carry ours). null = main tab.
    var activeTab by rememberSaveable { mutableStateOf<String?>(null) }

    // 虚拟 自动 分组只在程序自己生成的配置结构上有意义:机场原始配置自带
    // 自动选择分组,再插一个只会重复,且其选择目标 (auto) 在原始配置里
    // 不存在,点了必然无效。判定:存在我们生成的 auto 组。
    val autoGroup = groups.find { it.tag == MinimalConfigBuilder.AUTO_TAG }
    val virtualTabs = autoGroup != null

    val mainGroup = groups.find { it.tag == MinimalConfigBuilder.GROUP_TAG }
        // raw configs may not name any group "proxy" — fall back to the first
        // selector so the page and dashboard still have a main tab
        ?: groups.firstOrNull { it.type.equals("selector", ignoreCase = true) }
        ?: groups.firstOrNull()
    val currentTab: com.interstellar.proxy.core.CoreGroup? =
        activeTab?.let { t -> groups.find { it.tag == t } } ?: mainGroup
    val isMainTab = currentTab?.tag == mainGroup?.tag
    val tabSelectable = currentTab?.type?.equals("selector", ignoreCase = true) == true
    // the pool the generated config runs on: active sub, or the mix union
    val storedNodes = remember(subscriptions, activeId, mixEnabled, mixIds) {
        SubscriptionRepository.poolOf(subscriptions, activeId, mixEnabled, mixIds)
    }
    // mix source labels: tags follow pool order, so segment by subscription
    val sourceByTag = remember(subscriptions, storedNodes, mixEnabled, mixIds) {
        if (!mixEnabled) {
            emptyMap()
        } else {
            val names = buildList {
                subscriptions.filter { it.id in mixIds }.forEach { sub ->
                    repeat(sub.nodes.size) { add(sub.name) }
                }
            }
            MinimalConfigBuilder.tagsFor(storedNodes).zip(names).toMap()
        }
    }

    // ── 底部测速进度条与完成摘要 ──
    val testProg by viewModel.testProgress.collectAsState()
    // resolved in composition: computeNodesTestSummary runs outside composable scope
    val genericFailNote = stringResource(R.string.nodes_test_fail_generic)
    // The tags the run actually covers. Taken from the ViewModel - which is the side that
    // submitted them - rather than re-derived here: the summary used to count
    // `tagsFor(storedNodes)`, the pool the APP's generated config runs on, so a raw config (no
    // share links, empty pool) reported "0 nodes · 0 ok · 0 failed" beside five real latencies.
    val testedTags by viewModel.testTags.collectAsState()
    // This run's outcomes only - not the app-wide result cache, which accumulates across runs and
    // would report a previous run's successes for a run in which every node timed out.
    val testResult by viewModel.testResult.collectAsState()

    // The summary is derived from the run's own results, not from the test lifecycle.
    //
    // It used to be computed when `testing` flipped back to false. That worked only while the
    // client decided for itself when a run was over; the RPC returns as soon as the kernel has
    // SCHEDULED its round, so a lifecycle-triggered summary would snapshot an empty result set
    // every time. Deriving it keeps the same information, refreshes as results land, and gates
    // nothing.
    //
    // A terminal FAILURE now carries a completion time, so it is a real outcome: the failed count
    // includes it, and it advances the progress window instead of leaving the bar stuck. A member
    // that has not returned yet is pending, never failed - see computeNodesTestSummary.
    val testSummary: NodesTestSummary? =
        if (testedTags.isEmpty()) null
        else computeNodesTestSummary(testedTags, testResult, genericFailNote)
    val testRunning = testing
    // A member is pending while this run is being accounted and it has no
    // terminal result yet. testResult is this run's own outcome map, so a
    // previous run's success can never make a pending node look finished.
    val pendingTags: Set<String> =
        if (testRunning || testProg != null) {
            testedTags.filterTo(mutableSetOf()) { it !in testResult }
        } else {
            emptySet()
        }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
    ) {
        // 当前节点池来源:激活订阅;Mix 则多个订阅名以 · 连接
        val activeSub = subscriptions.find { it.id == activeId }
        val subNote = when {
            mixEnabled && mixIds.isNotEmpty() ->
                subscriptions.filter { it.id in mixIds }.joinToString(" · ") { it.name }
            activeSub != null -> activeSub.name
            else -> null
        }
        PageHeader(kicker = "NODES", title = stringResource(R.string.nodes_title), titleNote = subNote)

        val liveItems = remember(currentTab) {
            currentTab?.items ?: emptyList()
        }
        // tag → full node model, so cards and the detail sheet can show protocol info
        val nodeByTag = remember(storedNodes) {
            MinimalConfigBuilder.tagsFor(storedNodes).zip(storedNodes).toMap()
        }
        val allItems = remember(liveItems, storedNodes, urlTestResults, sourceByTag, nodeByTag) {
            if (liveItems.isNotEmpty()) {
                liveItems.map { item ->
                    NodeEntry(
                        tag = item.tag,
                        type = item.type,
                        // displayGroups already overlaid the complete result (delay + time) from
                        // one snapshot entry, so these two fields are always one result's pair.
                        delay = item.urlTestDelay,
                        testedAt = item.urlTestTime,
                        source = sourceByTag[item.tag],
                        node = nodeByTag[item.tag],
                    )
                }
            } else {
                val tags = MinimalConfigBuilder.tagsFor(storedNodes)
                storedNodes.zip(tags).map { (node, tag) ->
                    // No live member to project: the last complete result is still a fact about
                    // the node, and its pair comes from the map entry as a whole.
                    val result = urlTestResults[tag]
                    NodeEntry(
                        tag,
                        node.type.wire,
                        result?.delay ?: 0,
                        result?.completedAt ?: 0L,
                        source = sourceByTag[tag],
                        node = node,
                    )
                }
            }
        }
        val nodeItems = remember(allItems) { allItems.filterNot(::isGroupItem) }
        // Group references ride at the list head — only on GROUP tabs, where
        // they pick a nested sub-group inside the group (raw configs nest
        // selectors). The MAIN tab's group cards are gone: pointing main at a
        // urltest group is exactly what the ⚡ tab capsules already do, so the
        // cards read as dead weight. The auto group reference is always
        // skipped: the 自动 tab IS its switch.
        val groupItems = remember(allItems, isMainTab) {
            if (isMainTab) {
                emptyList()
            } else {
                allItems.filter(::isGroupItem).filterNot { it.tag == MinimalConfigBuilder.AUTO_TAG }
            }
        }
        // a group-tab test covers only that group's nodes — its member tags
        // that map into the stored pool (raw-config member names that don't
        // map degrade to a whole-pool run)
        val testScopeTags = if (isMainTab) {
            null
        } else {
            currentTab?.items?.map { it.tag }
                ?.filter { nodeByTag.containsKey(it) }
                ?.takeIf { it.isNotEmpty() }
        }
        // Selection precedence: LIVE core state first (fresh truth), then the
        // stored pick (instant feedback while the stopped core just baked it
        // into the config), then the config's baked default. Static-first
        // would shadow every runtime switch with a stale baked default.
        val runtimeSelected: String? =
            (liveSelectedByTag[currentTab?.tag] ?: currentTab?.selected)?.takeIf { it.isNotBlank() }
        val mainRuntimeSelected: String? = when {
            mainGroup == null -> null
            else -> liveSelectedByTag[mainGroup.tag]
                ?: storedSelected?.takeIf { it.isNotBlank() }
                ?: mainGroup.selected
        }?.takeIf { it.isNotBlank() }
        val selectedTag = when {
            !isMainTab -> {
                // A concrete main selection that lives in THIS group (a manual
                // pick made from the tab) wins the highlight; otherwise the
                // group's own selection (auto pick / pinned node) shows.
                val mainSel = mainRuntimeSelected
                if (mainSel != null && groups.none { it.tag == mainSel } &&
                    currentTab?.items?.any { it.tag == mainSel } == true
                ) {
                    mainSel
                } else {
                    runtimeSelected ?: ""
                }
            }
            else -> {
                val sel = mainRuntimeSelected
                // 选中项本身是个分组(auto / 机场 ♻️)时,高亮穿透到该分组
                // 当前指向的节点 —— 点自动后主列表能看到实际出口
                val through = if (sel != null && groups.any { it.tag == sel }) {
                    liveSelectedByTag[sel] ?: groups.find { it.tag == sel }?.selected
                } else {
                    sel
                }
                through
                    ?: storedSelected.takeIf { it.isNotBlank() }
                    ?: MinimalConfigBuilder.AUTO_TAG
            }
        }

        if (nodeItems.isEmpty()) {
            EmptyHint(
                text = if (mixEnabled) {
                    stringResource(R.string.nodes_empty_mix)
                } else if (activeSub == null) {
                    // An empty node pool is not the same as no active subscription: a raw
                    // config has no share-link pool at all, and a provider-fed one only gets
                    // members once the core publishes them.
                    stringResource(R.string.nodes_empty_no_subscription)
                } else {
                    stringResource(R.string.nodes_empty_no_nodes)
                },
            )
            return@Column
        }

        // ── 分组 tab: 虚拟 自动/智能 置前(仅程序生成配置),后跟真实分组 ──
        val tabs = buildList {
            if (virtualTabs) {
                add(GroupTab(MinimalConfigBuilder.AUTO_TAG, auto = true))
            }
            groups.filterNot { virtualTabs && it.tag == MinimalConfigBuilder.AUTO_TAG }.forEach {
                add(GroupTab(it.tag, auto = it.type.equals("urltest", ignoreCase = true)))
            }
        }
        if (tabs.size > 1) {
            GroupTabRow(
                tabs = tabs,
                selectedTag = activeTab ?: mainGroup?.tag,
                onSelect = { tag ->
                    when {
                        else -> {
                            activeTab = if (tag == mainGroup?.tag) null else tag
                            // tapping a urltest group tab (自动 / airport ♻️)
                            // that the main selector carries = switch onto it
                            val tapped = groups.find { it.tag == tag }
                            val main = mainGroup
                            if (tapped != null && main != null &&
                                tapped.type.equals("urltest", ignoreCase = true) &&
                                main.items.any { it.tag == tag } &&
                                main.selected != tag
                            ) {
                                viewModel.selectNode(main.tag, tag)
                            }
                        }
                    }
                },
                modifier = Modifier.padding(bottom = 10.dp),
            )
        }

        // 状态不设横幅:插入/移除文字行会把列表挤跑。当前自动/智能/组
        // 选择一律用高亮表达 —— 选中 tab、当前节点卡片、主 tab 组引用卡片。

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            SegmentedControl(
                items = listOf(
                    stringResource(R.string.nodes_sort_delay),
                    stringResource(R.string.nodes_sort_name),
                ),
                selected = sortMode,
                onSelect = { sortMode = it },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (gridView) colors.primaryMuted else colors.panel)
                    .pressableClick { viewModel.setNodesGridView(!gridView) },
            ) {
                Icon(
                    imageVector = if (gridView) Icons.Filled.ViewAgenda else Icons.Filled.GridView,
                    contentDescription = if (gridView) stringResource(R.string.nodes_view_list) else stringResource(R.string.nodes_view_grid),
                    tint = if (gridView) colors.primary else colors.text,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            val testProgress by viewModel.testProgress.collectAsState()
            val testActive = testing || testProgress != null
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.primaryMuted)
                    .pressableClick {
                        // main tab → whole pool; group tab → only its own group
                        viewModel.urlTest(if (isMainTab) null else currentTab?.tag, testScopeTags)
                    }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                if (testActive) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "spin")
                        val sweep by transition.animateFloat(
                            initialValue = 0f,
                            targetValue = 360f,
                            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                                androidx.compose.animation.core.tween(
                                    900,
                                    easing = androidx.compose.animation.core.LinearEasing,
                                ),
                            ),
                            label = "spinA",
                        )
                        androidx.compose.foundation.Canvas(modifier = Modifier.size(14.dp)) {
                            drawArc(
                                color = colors.primary,
                                startAngle = sweep,
                                sweepAngle = 270f,
                                useCenter = false,
                                style = androidx.compose.ui.graphics.drawscope.Stroke(
                                    2.dp.toPx(),
                                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                ),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(R.string.nodes_url_testing),
                            color = colors.primary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                } else {
                    Text(stringResource(R.string.nodes_url_test), color = colors.primary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        message?.let {
            Text(
                it,
                color = colors.warning,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        // ── 进度条/统计摘要: 悬于节点卡片上方 ──
        //
        // The bar tracks the DISPLAY window, not the RPC: `testProg != null` lasts until every
        // node of the target has reported, while the RPC itself is over almost immediately (the
        // core schedules its round and returns). `testRunning` is still included so that a run
        // whose target size is unknown - progress null by design - shows 测速中… rather than
        // nothing at all.
        if (testRunning || testProg != null || testSummary != null) {
            TestSummaryBar(
                running = testRunning || testProg != null,
                progress = testProg,
                summary = testSummary,
                onDismiss = { viewModel.dismissTestSummary() },
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        val sorted = remember(nodeItems, sortMode) {
            when (sortMode) {
                1 -> nodeItems.sortedBy { it.tag.lowercase() }
                else -> nodeItems.sortedBy { item ->
                    // Only a successful delay ranks. A timeout (0 with a time) and an untested
                    // member both have no latency to compare and sort last, never first.
                    if (item.delay > 0) item.delay else Int.MAX_VALUE
                }
            }
        }
        // 组引用卡片置顶,后跟按序节点
        val displayed = groupItems + sorted
        val nodeCtx = androidx.compose.ui.platform.LocalContext.current
        // Only a selector has a manual member to set. A urltest/loadbalance group - or a page
        // whose tab is not a group at all - must not send a selection the core refuses.
        val selectionGroup = currentTab?.tag
        val onNodeTap: (NodeEntry) -> Unit = { item ->
            when {
                // group reference card (group tabs only): select it within the
                // group's own selector (nested pick). A urltest group can't hold
                // a selection — jump to the tapped group's tab instead of a dead tap
                isGroupItem(item) -> if (isMainTab || tabSelectable) {
                    viewModel.selectNode(currentTab?.tag ?: MinimalConfigBuilder.GROUP_TAG, item.tag)
                } else if (groups.any { it.tag == item.tag }) {
                    activeTab = item.tag
                } else {
                    Unit
                }

                // a node tap on a group tab ALWAYS switches traffic and lands
                // on manual: generated configs carry every node in the main
                // selector, so the pick goes straight there (a urltest group
                // can't hold one); raw configs whose group holds nodes the main
                // lacks pin the node inside the group and route main through it
                !isMainTab -> {
                    val tab = currentTab
                    if (tab != null && tabSelectable &&
                        mainGroup?.items?.any { it.tag == item.tag } != true
                    ) {
                        viewModel.selectNodeViaGroup(tab.tag, item.tag)
                    } else {
                        viewModel.selectNode(mainGroup?.tag ?: MinimalConfigBuilder.GROUP_TAG, item.tag)
                    }
                }

                else -> if (tabSelectable && selectionGroup != null) {
                    viewModel.selectNode(selectionGroup, item.tag)
                } else {
                    Unit
                }
            }
        }

        if (gridView) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                // adaptive by width, capped at 3 columns per row
                val columns = ((maxWidth / 148.dp).toInt() + 1).coerceIn(1, 3)
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(displayed, key = { it.tag }) { item ->
                        NodeGridCell(
                            item = item,
                            selected = item.tag == selectedTag,
                            pending = item.tag in pendingTags,
                            onClick = { onNodeTap(item) },
                            onLongPress = { if (!isGroupItem(item)) detailItem = item },
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                items(displayed, key = { it.tag }) { item ->
                    NodeRow(
                        item = item,
                        selected = item.tag == selectedTag,
                        pending = item.tag in pendingTags,
                        onClick = { onNodeTap(item) },
                        onLongPress = { if (!isGroupItem(item)) detailItem = item },
                    )
                }
            }
        }
    }

    detailItem?.let { item ->
        NodeDetailSheet(item = item, onDismiss = { detailItem = null })
    }
}

/** Stats snapshot shown after a url-test run finishes. */
private data class NodesTestSummary(
    val total: Int,
    val okCount: Int,
    val minMs: Int,
    val maxMs: Int,
    val p50: Int,
    val p95: Int,
    val failed: Int = 0,
    /** Generic note for nodes the kernel reported as timed out / failed. */
    val failNote: String? = null,
)

/**
 * Count only outcomes this run actually received.
 *
 * The previous version computed `tags.size - successes`, so every member that had not returned yet
 * - and every member the kernel skipped - was shown as failed. Now a finished failure is a
 * terminal result of its own, and a member with no result is pending: it neither inflates the
 * failed count nor pretends to have a latency.
 */
private fun computeNodesTestSummary(
    tags: List<String>,
    results: Map<String, UrlTestResult>,
    genericFailNote: String,
): NodesTestSummary {
    val summary = summarizeUrlTest(tags, results)
    return NodesTestSummary(
        total = summary.total,
        okCount = summary.ok,
        minMs = summary.minMs,
        maxMs = summary.maxMs,
        p50 = summary.p50,
        p95 = summary.p95,
        failed = summary.failed,
        failNote = if (summary.failed > 0) genericFailNote else null,
    )
}

@Composable
private fun TestSummaryBar(
    running: Boolean,
    progress: Pair<Int, Int>?,
    summary: NodesTestSummary?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalInterstellarColors.current
    val modeLabel = stringResource(R.string.nodes_url_test)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.panelSolid)
            .pressableClick { onDismiss() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        if (running) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.nodes_mode_running_fmt, modeLabel),
                    color = colors.text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    progress?.let { "${it.first}/${it.second}" } ?: "…",
                    color = colors.textTertiary,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    stringResource(R.string.nodes_summary_pending_hint),
                    color = colors.textTertiary,
                    fontSize = 10.sp,
                )
            }
            Spacer(Modifier.height(8.dp))
            val fraction = progress?.takeIf { it.second > 0 }?.let { it.first.toFloat() / it.second } ?: 0f
            androidx.compose.material3.LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = colors.primary,
                trackColor = colors.primaryMuted,
            )
        }
        // NOT `else if`, and deliberately not gated on `running` either.
        //
        // The two rows answer different questions and neither can wait for the other: the progress
        // row closes when every submitted node has reported, while the verdict is already known
        // and merely firms up as more results land. A finished failure now reports a completion
        // time, so it is both a verdict outcome and progress; a member that was skipped or has not
        // answered yet is pending. Gating the verdict on the progress window meant a run
        // containing a failed node could show no verdict at all - the same unreachable-condition
        // mistake as the old completion gate, one layer up.
        if (summary != null) {
            val summaryModeLabel = stringResource(R.string.nodes_url_test)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.nodes_mode_done_fmt, summaryModeLabel),
                    color = colors.primary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(
                        R.string.nodes_summary_stats_fmt,
                        summary.total,
                        summary.okCount,
                        summary.failed,
                    ),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(stringResource(R.string.nodes_summary_tap_close), color = colors.textTertiary, fontSize = 10.sp)
            }
            if (summary.okCount > 0) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(
                        R.string.nodes_summary_delays_fmt,
                        summary.minMs,
                        summary.p50,
                        summary.p95,
                        summary.maxMs,
                    ),
                    color = colors.textTertiary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            if (summary.failNote != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.nodes_summary_fail_reason_fmt, summary.failNote),
                    color = if (summary.okCount == 0) colors.danger else colors.textTertiary,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NodeRow(
    item: NodeEntry,
    selected: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
) {
    val colors = LocalInterstellarColors.current
    val light = 0.2126f * colors.bg.red + 0.7152f * colors.bg.green + 0.0722f * colors.bg.blue > 0.5f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (selected) {
                    Modifier
                        .background(colors.primaryMuted)
                        .border(1.dp, colors.primaryBorder, RoundedCornerShape(14.dp))
                } else {
                    Modifier.glassSurface(14.dp, light, colors.panelTop, colors.panelBottom, colors.border)
                },
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongPress,
            )
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) colors.primary else colors.border),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    // group cards carry functional tags — localize for display only
                    if (isGroupItem(item)) localizedGroupName(item.label) else item.label,
                    color = if (selected) colors.text else colors.textSecondary,
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    when {
                        isGroupItem(item) && item.type.equals("urltest", true) -> stringResource(R.string.nodes_group_urltest_arrow)
                        isGroupItem(item) -> stringResource(R.string.nodes_group_arrow)
                        item.node != null -> "${item.node.protocolSummary()} · ${item.node.server}:${item.node.port}"
                        // A provider node exists only in the core: there is no stored ProxyNode
                        // to summarise, so the wire type the core reported is the protocol fact
                        // the card can still show.
                        item.type.isNotBlank() -> item.type.uppercase()
                        else -> ""
                    },
                    color = colors.textTertiary,
                    fontSize = 11.sp,
                    fontFamily = if (isGroupItem(item)) null else FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            item.source?.let { source ->
                Spacer(Modifier.width(8.dp))
                Text(
                    source,
                    color = colors.textTertiary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 128.dp),
                )
            }
            if (isGroupItem(item)) {
                Text("›", color = colors.textTertiary, fontSize = 18.sp)
            } else if (pending) {
                TestingSpinner()
            } else {
                DelayBadge(delay = item.delay, completedAt = item.testedAt)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NodeGridCell(
    item: NodeEntry,
    selected: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
) {
    val colors = LocalInterstellarColors.current
    val light = 0.2126f * colors.bg.red + 0.7152f * colors.bg.green + 0.0722f * colors.bg.blue > 0.5f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(104.dp)
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (selected) {
                    Modifier
                        .background(colors.primaryMuted)
                        .border(1.dp, colors.primaryBorder, RoundedCornerShape(14.dp))
                } else {
                    Modifier.glassSurface(14.dp, light, colors.panelTop, colors.panelBottom, colors.border)
                },
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongPress,
            )
            .padding(10.dp),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(end = 4.dp, bottom = 40.dp),
        ) {
            Text(
                // group cards carry functional tags — localize for display only
                if (isGroupItem(item)) localizedGroupName(item.label) else item.label,
                color = if (selected) colors.text else colors.textSecondary,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            item.source?.let { source ->
                Spacer(Modifier.height(2.dp))
                Text(
                    source,
                    color = colors.textTertiary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // 协议信息独占一行（全宽），延迟徽章另起一行靠右；分组引用不带延迟
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(end = 4.dp),
        ) {
            when {
                isGroupItem(item) -> Text(
                    if (item.type.equals("urltest", true)) stringResource(R.string.nodes_group_urltest) else stringResource(R.string.nodes_group),
                    color = colors.textTertiary,
                    fontSize = 10.sp,
                    maxLines = 1,
                )

                item.node != null -> {
                    Text(
                        item.node.protocolSummary(),
                        color = colors.textTertiary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(5.dp))
                }

                // Provider nodes have no stored ProxyNode; the core's wire type is what the card
                // can show instead of an empty protocol line.
                item.type.isNotBlank() -> {
                    Text(
                        item.type.uppercase(),
                        color = colors.textTertiary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(5.dp))
                }
            }
            if (!isGroupItem(item)) {
                if (pending) {
                    TestingSpinner(modifier = Modifier.align(Alignment.End))
                } else {
                    DelayBadge(
                        delay = item.delay,
                        completedAt = item.testedAt,
                        modifier = Modifier.align(Alignment.End),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NodeDetailSheet(item: NodeEntry, onDismiss: () -> Unit) {
    val colors = LocalInterstellarColors.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.panelSolid,
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 26.dp),
        ) {
            Text(stringResource(R.string.nodes_detail_title), color = colors.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))
            DetailRow(stringResource(R.string.nodes_detail_name), item.tag)
            item.source?.let { DetailRow(stringResource(R.string.nodes_detail_source), it) }
            DetailRow(stringResource(R.string.nodes_detail_delay), when (urlTestDisplay(item.delay, item.testedAt)) {
                UrlTestDisplay.Delay -> stringResource(R.string.nodes_delay_ms_fmt, item.delay)
                UrlTestDisplay.Timeout -> stringResource(R.string.nodes_delay_timeout)
                UrlTestDisplay.Untested -> stringResource(R.string.nodes_delay_untested_full)
            })
            DetailRow(
                stringResource(R.string.nodes_detail_last_test),
                if (item.testedAt > 0) {
                    java.text.DateFormat.getDateTimeInstance()
                        .format(java.util.Date(item.testedAt * 1000))
                } else {
                    "—"
                },
            )

            // A provider node is unknown to the stored node model, so the only protocol fact
            // available for it is the wire type the core reported with the member.
            if (item.node == null && item.type.isNotBlank()) {
                SheetSection(stringResource(R.string.nodes_section_protocol))
                DetailRow(stringResource(R.string.nodes_detail_type), item.type.uppercase())
            }

            item.node?.let { n ->
                SheetSection(stringResource(R.string.nodes_section_protocol))
                DetailRow(stringResource(R.string.nodes_detail_type), n.type.wire)
                DetailRow(stringResource(R.string.nodes_detail_network), when (n.network) {
                    "tcp" -> "TCP"
                    "ws" -> "WebSocket"
                    "grpc" -> "gRPC"
                    "http" -> "HTTP/2"
                    "h2" -> "HTTP/2"
                    "quic" -> "QUIC"
                    else -> n.network
                })
                DetailRow(
                    stringResource(R.string.nodes_detail_security),
                    when {
                        n.reality != null -> "REALITY"
                        n.tls -> "TLS"
                        else -> stringResource(R.string.nodes_security_none)
                    },
                )
                DetailRow(stringResource(R.string.nodes_detail_summary), n.protocolSummary())
                n.flow?.let { DetailRow("Flow", it) }
                n.sni?.let { DetailRow("SNI", it) }
                n.alpn?.takeIf { it.isNotEmpty() }?.let { DetailRow("ALPN", it.joinToString(", ")) }
                n.fingerprint?.let { DetailRow(stringResource(R.string.nodes_detail_utls_fingerprint), it) }
                if (n.insecure == true) DetailRow(stringResource(R.string.nodes_detail_allow_insecure), stringResource(R.string.nodes_value_yes))

                SheetSection(stringResource(R.string.nodes_section_server))
                DetailRow(stringResource(R.string.nodes_detail_address), n.server)
                DetailRow(stringResource(R.string.nodes_detail_port), "${n.port}")
                n.udp?.let { DetailRow("UDP", if (it) stringResource(R.string.nodes_value_supported) else stringResource(R.string.nodes_value_unsupported)) }
                n.wsPath?.let { DetailRow(stringResource(R.string.nodes_detail_ws_path), it) }
                n.grpcServiceName?.let { DetailRow(stringResource(R.string.nodes_detail_grpc_service), it) }
                n.httpHost?.takeIf { it.isNotEmpty() }?.let { DetailRow("HTTP Host", it.joinToString(", ")) }
                n.httpPath?.let { DetailRow(stringResource(R.string.nodes_detail_http_path), it) }
                n.headers?.takeIf { it.isNotEmpty() }?.let {
                    DetailRow(stringResource(R.string.nodes_detail_extra_headers), it.entries.joinToString(" · ") { (k, v) -> "$k=$v" })
                }

                // 协议特定参数
                val params = buildList {
                    n.method?.let { add(stringResource(R.string.nodes_param_cipher) to it) }
                    n.alterId?.let { add("alterId" to "$it") }
                    n.security?.let { add(stringResource(R.string.nodes_param_vmess_cipher) to it) }
                    if (n.type == com.interstellar.proxy.data.model.NodeType.HYSTERIA2 && !n.hy2ObfsPassword.isNullOrBlank()) {
                        add(stringResource(R.string.nodes_param_obfs) to stringResource(R.string.nodes_value_enabled))
                    }
                    n.upMbps?.let { add(stringResource(R.string.nodes_param_up) to "$it Mbps") }
                    n.downMbps?.let { add(stringResource(R.string.nodes_param_down) to "$it Mbps") }
                    n.congestionControl?.let { add(stringResource(R.string.nodes_param_cc) to it) }
                    n.udpRelayMode?.let { add(stringResource(R.string.nodes_param_udp_relay) to it) }
                    n.shadowTls?.let { add("Shadow-TLS" to "v${it.version}") }
                    n.plugin?.let { p ->
                        add(
                            stringResource(R.string.nodes_param_plugin) to buildString {
                                append(p)
                                n.pluginOpts?.takeIf { it.isNotEmpty() }?.let { opts ->
                                    append(" (")
                                    append(opts.entries.joinToString("; ") { (k, v) -> "$k=$v" })
                                    append(")")
                                }
                            },
                        )
                    }
                    n.wireguard?.let { wg ->
                        add("WireGuard" to stringResource(R.string.nodes_param_wireguard_fmt, wg.localAddress.size, wg.mtu ?: 1420))
                    }
                }
                if (params.isNotEmpty()) {
                    SheetSection(stringResource(R.string.nodes_section_params))
                    params.forEach { (k, v) -> DetailRow(k, v) }
                }

                SheetSection(stringResource(R.string.nodes_section_credentials))
                n.uuid?.let { DetailRow("UUID", it) }
                n.password?.let { DetailRow(stringResource(R.string.nodes_detail_password), it) }
                n.username?.let { DetailRow(stringResource(R.string.nodes_detail_username), it) }
                n.sshUser?.let { DetailRow(stringResource(R.string.nodes_detail_ssh_user), it) }
                n.sshKey?.let { DetailRow(stringResource(R.string.nodes_detail_ssh_key), it) }
                n.hy2ObfsPassword?.let { DetailRow(stringResource(R.string.nodes_detail_obfs_password), it) }
                n.reality?.let { reality ->
                    DetailRow(stringResource(R.string.nodes_detail_reality_pubkey), reality.publicKey)
                    reality.shortId?.let { DetailRow("REALITY shortId", it) }
                }
                n.wireguard?.let { wg ->
                    DetailRow(stringResource(R.string.nodes_detail_wg_privkey), wg.privateKey)
                    wg.peerPublicKey?.let { DetailRow(stringResource(R.string.nodes_detail_wg_peer_pubkey), it) }
                    wg.preSharedKey?.let { DetailRow("PSK", it) }
                }
                if (n.uuid == null && n.password == null && n.sshUser == null && n.username == null &&
                    n.sshKey == null && n.hy2ObfsPassword == null && n.reality == null && n.wireguard == null
                ) {
                    DetailRow("—", stringResource(R.string.nodes_detail_no_credentials))
                }
            }
        }
    }
}

@Composable
private fun SheetSection(title: String) {
    val colors = LocalInterstellarColors.current
    Text(
        title,
        color = colors.textTertiary,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 2.sp,
        modifier = Modifier.padding(top = 14.dp, bottom = 2.dp),
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    val colors = LocalInterstellarColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = colors.textTertiary, fontSize = 13.sp)
        Spacer(Modifier.weight(1f))
        Text(
            value,
            color = colors.text,
            fontSize = 13.sp,
            // long credentials (keys) wrap instead of being cut off
            maxLines = if (value.length > 60) 8 else 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

/** Per-node in-run spinner that replaces the delay badge while testing. */
@Composable
private fun TestingSpinner(modifier: Modifier = Modifier) {
    val color = LocalInterstellarColors.current.primary
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "nodeSpin")
    val sweep by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(750, easing = androidx.compose.animation.core.LinearEasing),
        ),
        label = "nodeSpinA",
    )
    androidx.compose.foundation.Canvas(modifier = modifier.size(14.dp)) {
        drawArc(
            color = color,
            startAngle = sweep,
            sweepAngle = 270f,
            useCenter = false,
            style = androidx.compose.ui.graphics.drawscope.Stroke(
                2.dp.toPx(),
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
            ),
        )
    }
}

@Composable
fun DelayBadge(delay: Int, completedAt: Long = 0L, modifier: Modifier = Modifier) {
    val colors = LocalInterstellarColors.current
    val timeoutLabel = stringResource(R.string.nodes_delay_timeout)
    val untestedLabel = stringResource(R.string.nodes_delay_untested)
    // The two fields decide the state: a completion time makes this a real result, and only a
    // positive delay inside it is a success. No magic threshold turns a legitimate delay into a
    // timeout, and a failure is never inferred from a zero alone.
    val (text, color) = when (urlTestDisplay(delay, completedAt)) {
        UrlTestDisplay.Untested -> untestedLabel to colors.textTertiary
        UrlTestDisplay.Timeout -> timeoutLabel to colors.danger
        UrlTestDisplay.Delay -> when {
            delay < 200 -> stringResource(R.string.nodes_delay_ms_badge_fmt, delay) to colors.success
            delay < 300 -> stringResource(R.string.nodes_delay_ms_badge_fmt, delay) to colors.warning
            else -> stringResource(R.string.nodes_delay_ms_badge_fmt, delay) to colors.danger
        }
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, color = color, fontSize = 12.sp)
    }
}

@Composable
fun EmptyHint(text: String) {
    val colors = LocalInterstellarColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 60.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Text(text, color = colors.textTertiary, fontSize = 13.sp)
    }
}

/** One tab chip: a real core group, or a virtual 自动/智能 entry. */
private data class GroupTab(val tag: String, val auto: Boolean)

/** Wrapping group tabs (airport configs carry a dozen+ groups). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun GroupTabRow(
    tabs: List<GroupTab>,
    selectedTag: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalInterstellarColors.current
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        tabs.forEach { tab ->
            val selected = tab.tag == selectedTag
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) colors.primaryMuted else colors.bgDeep)
                    .border(
                        1.dp,
                        if (selected) colors.primaryBorder else colors.border,
                        RoundedCornerShape(50),
                    )
                    .pressableClick { onSelect(tab.tag) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                Text(
                    // functional group tag — localize for display only
                    localizedGroupName(tab.tag),
                    color = if (selected) colors.primary else colors.textSecondary,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                )
                if (tab.auto) {
                    Spacer(Modifier.width(5.dp))
                    Text(
                        "⚡",
                        color = if (selected) colors.primary else colors.textTertiary,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}
