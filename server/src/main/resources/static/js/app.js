const state = {
    section: 'chat',          // 'chat' | 'benchmark'
    chatSubView: 'conversation', // 'conversation' | 'trace'
    currentSessionId: null,
    currentSessionTitle: '新聊天',
    sessions: [],
    turns: [],                // [{ turnIndex, question, taskId }]
    selectedTaskId: null,
    isWaitingReply: false,
    chatEs: null,
    benchEs: null,
    typingTimer: null
};

const HERO_GREETING = '我能帮你做些什么？';

function playHeroTypewriter() {
    const textEl = document.getElementById('heroTypingText');
    const caretEl = document.getElementById('heroCaret');
    if (!textEl || !caretEl) return;

    if (state.typingTimer) {
        clearTimeout(state.typingTimer);
        state.typingTimer = null;
    }

    textEl.textContent = '';
    caretEl.classList.remove('done');

    let idx = 0;
    const step = () => {
        if (idx < HERO_GREETING.length) {
            idx++;
            textEl.textContent = HERO_GREETING.slice(0, idx);
            // 轻微随机节奏（40~65ms/字），总耗时约 0.45 秒，轻快自然
            const delay = 40 + Math.floor(Math.random() * 25);
            state.typingTimer = setTimeout(step, delay);
        } else {
            // 打完字停留半秒后让光标柔和淡出
            state.typingTimer = setTimeout(() => {
                caretEl.classList.add('done');
            }, 550);
        }
    };

    state.typingTimer = setTimeout(step, 120);
}

/* ==================== 导航与视图切换 ==================== */

function switchSection(section) {
    state.section = section;
    document.getElementById('chatSection').classList.toggle('hidden', section !== 'chat');
    document.getElementById('benchmarkSection').classList.toggle('hidden', section !== 'benchmark');
    document.getElementById('navBenchmark').classList.toggle('active', section === 'benchmark');
    document.getElementById('navNewChat').classList.toggle('active', section === 'chat' && !state.currentSessionId);
    renderSessionSidebar();
    if (section === 'benchmark') {
        loadBenchmarkRun();
    }
}

function setChatSubView(view) {
    state.chatSubView = view;
    document.getElementById('tabChatBtn').classList.toggle('active', view === 'conversation');
    document.getElementById('tabTraceBtn').classList.toggle('active', view === 'trace');
    document.getElementById('conversationPane').classList.toggle('hidden', view !== 'conversation');
    document.getElementById('tracePane').classList.toggle('hidden', view !== 'trace');
}

function setBenchSubView(view) {
    document.getElementById('benchOverviewBtn').classList.toggle('active', view === 'overview');
    document.getElementById('benchTraceBtn').classList.toggle('active', view === 'trace');
    document.getElementById('benchOverviewPane').classList.toggle('hidden', view !== 'overview');
    document.getElementById('benchTracePane').classList.toggle('hidden', view !== 'trace');
}

function startNewChat() {
    if (state.chatEs) state.chatEs.close();
    state.currentSessionId = null;
    state.currentSessionTitle = '新聊天';
    state.turns = [];
    state.selectedTaskId = null;
    state.isWaitingReply = false;

    switchSection('chat');
    setChatSubView('conversation');
    document.getElementById('chatSection').classList.add('is-empty');
    document.getElementById('messageStream').innerHTML = '';
    document.getElementById('chatTimeline').innerHTML = '';
    document.getElementById('turnTabs').innerHTML = '';
    hideTraceBadge();

    const input = document.getElementById('promptInput');
    input.value = '';
    input.focus();
    playHeroTypewriter();
}

function quickFill(text) {
    const input = document.getElementById('promptInput');
    input.value = text;
    handleSend();
}

/* ==================== 会话列表与对话流 ==================== */

async function loadSessions() {
    const res = await fetch('/api/v1/sessions');
    if (!res.ok) return;
    state.sessions = await res.json();
    renderSessionSidebar();
}

function renderSessionSidebar() {
    const box = document.getElementById('sessionList');
    box.innerHTML = '';
    state.sessions.forEach(s => {
        const item = document.createElement('div');
        const isActive = state.section === 'chat' && s.sessionId === state.currentSessionId;
        item.className = 'session-item' + (isActive ? ' active' : '');
        // 纯净展示标题，不带任何 #id 或 rev 调试后缀
        item.textContent = s.title;
        item.onclick = () => openSession(s.sessionId, s.title);
        box.appendChild(item);
    });
}

async function openSession(sessionId, title) {
    state.currentSessionId = sessionId;
    state.currentSessionTitle = title || '对话';
    state.isWaitingReply = false;
    switchSection('chat');
    setChatSubView('conversation');
    document.getElementById('navNewChat').classList.remove('active');
    document.getElementById('currentSessionTitle').textContent = state.currentSessionTitle;

    await refreshMessages(true);
}

async function refreshMessages(autoSelectLastTurn = false) {
    if (!state.currentSessionId) return;
    const res = await fetch(`/api/v1/sessions/${state.currentSessionId}/messages`);
    if (!res.ok) return;
    const msgs = await res.json();

    const chatSec = document.getElementById('chatSection');
    if (msgs.length === 0 && !state.isWaitingReply) {
        chatSec.classList.add('is-empty');
        return;
    }
    chatSec.classList.remove('is-empty');

    const stream = document.getElementById('messageStream');
    const inner = document.createElement('div');
    inner.className = 'message-inner';

    const turns = [];
    msgs.forEach(m => {
        if (m.speaker === 'user') {
            turns.push({ turnIndex: turns.length + 1, question: m.content, taskId: m.taskId });
        }
        const row = document.createElement('div');
        row.className = 'msg-row ' + m.speaker;

        const bubble = document.createElement('div');
        bubble.className = 'bubble';
        bubble.textContent = m.content;
        row.appendChild(bubble);

        if (m.speaker === 'assistant') {
            const btn = document.createElement('button');
            btn.className = 'trace-link';
            btn.textContent = '查看本轮执行轨迹';
            btn.onclick = () => {
                subscribeChatTrace(m.taskId);
                setChatSubView('trace');
            };
            row.appendChild(btn);
        }
        inner.appendChild(row);
    });

    if (state.isWaitingReply) {
        const thinking = document.createElement('div');
        thinking.className = 'thinking-row';
        thinking.innerHTML = '<span class="live-dot"></span><span>正在思考与调用工具…</span>';
        inner.appendChild(thinking);
    }

    stream.innerHTML = '';
    stream.appendChild(inner);
    stream.scrollTop = stream.scrollHeight;

    state.turns = turns;
    renderTurnTabs();
    if (autoSelectLastTurn && turns.length > 0) {
        const latestTaskId = turns[turns.length - 1].taskId;
        subscribeChatTrace(latestTaskId, true);
    }
}

async function handleSend() {
    if (state.isWaitingReply) return;
    const input = document.getElementById('promptInput');
    const text = input.value.trim();
    if (!text) return;

    input.value = '';
    document.getElementById('sendBtn').disabled = true;
    state.isWaitingReply = true;

    try {
        // 若当前处于“新聊天”空状态，自动用第一句话前 14 个字静默创建会话，无需弹窗打断用户
        if (!state.currentSessionId) {
            const autoTitle = text.length > 14 ? text.slice(0, 14) + '…' : text;
            const sRes = await fetch('/api/v1/sessions', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
                body: JSON.stringify({ title: autoTitle })
            });
            const created = await sRes.json();
            state.currentSessionId = created.sessionId;
            state.currentSessionTitle = created.title;
            document.getElementById('currentSessionTitle').textContent = created.title;
            document.getElementById('navNewChat').classList.remove('active');
            await loadSessions();
        }

        const mRes = await fetch(`/api/v1/sessions/${state.currentSessionId}/messages`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
            body: JSON.stringify({ message: text, attachmentIds: [] })
        });

        if (!mRes.ok) {
            state.isWaitingReply = false;
            document.getElementById('sendBtn').disabled = false;
            return;
        }

        const data = await mRes.json();
        await refreshMessages(false);

        if (data.taskId) {
            subscribeChatTrace(data.taskId, false);
        }
    } catch (_) {
        state.isWaitingReply = false;
        document.getElementById('sendBtn').disabled = false;
    }
}

/* ==================== 执行轨迹订阅（隐藏在顶部开关后，后台静默收集） ==================== */

function renderTurnTabs() {
    const box = document.getElementById('turnTabs');
    box.innerHTML = '';
    if (state.turns.length <= 1) return;

    state.turns.forEach(t => {
        const chip = document.createElement('button');
        chip.className = 'turn-chip' + (t.taskId === state.selectedTaskId ? ' active' : '');
        const shortQ = t.question.length > 12 ? t.question.slice(0, 12) + '…' : t.question;
        chip.textContent = `第 ${t.turnIndex} 轮 · ${shortQ}`;
        chip.onclick = () => subscribeChatTrace(t.taskId, true);
        box.appendChild(chip);
    });
}

function subscribeChatTrace(taskId, isHistorical = false) {
    if (state.chatEs) state.chatEs.close();
    state.selectedTaskId = taskId;
    renderTurnTabs();

    const timeline = document.getElementById('chatTimeline');
    timeline.innerHTML = '<div class="empty-trace">正在同步执行轨迹…</div>';

    const seen = new Set();
    let stepCounter = 0;
    if (!isHistorical) {
        document.getElementById('traceLiveDot').classList.remove('hidden');
    }

    const es = new EventSource(`/api/v1/tasks/${taskId}/events?after=0`);
    state.chatEs = es;

    es.onmessage = async (e) => {
        const ev = JSON.parse(e.data);
        const key = `${ev.taskId}:${ev.eventNo}`;
        if (seen.has(key)) return;
        seen.add(key);

        if (stepCounter === 0) timeline.innerHTML = '';
        stepCounter++;
        updateStepCountBadge(stepCounter);
        timeline.appendChild(buildStepCard(ev, stepCounter));

        if (['completed', 'abstained', 'failed', 'cancelled'].includes(ev.kind)) {
            es.close();
            document.getElementById('traceLiveDot').classList.add('hidden');
            if (state.isWaitingReply) {
                state.isWaitingReply = false;
                document.getElementById('sendBtn').disabled = false;
                await refreshMessages(false);
                await loadSessions();
            }
        }
    };

    es.onerror = () => {
        document.getElementById('traceLiveDot').classList.add('hidden');
        state.isWaitingReply = false;
        document.getElementById('sendBtn').disabled = false;
    };
}
function updateStepCountBadge(count) {
    const badge = document.getElementById('traceStepCount');
    badge.textContent = `${count} 步`;
    badge.classList.remove('hidden');
}

function hideTraceBadge() {
    document.getElementById('traceLiveDot').classList.add('hidden');
    document.getElementById('traceStepCount').classList.add('hidden');
}

function buildStepCard(ev, index) {
    const card = document.createElement('div');
    card.className = 'step-card';

    const labelMap = {
        delegated: '子代理委派',
        format_breaker: '格式异常换路',
        tool_finished: '工具执行返回',
        completed: '生成最终结论',
        abstained: '证据不足弃答',
        failed: '执行中止'
    };
    const tagText = labelMap[ev.kind] || ev.kind;
    const roundText = ev.round ? `第 ${ev.round} 轮决策` : `步骤 ${index}`;

    card.innerHTML = `
    <div class="step-head">
      <span class="step-tag ${ev.kind}">${tagText}</span>
      <span>${roundText}</span>
    </div>
    <div class="step-body">${describeEvent(ev)}</div>
  `;
    return card;
}

function describeEvent(ev) {
    if (ev.kind === 'delegated') {
        return `主代理选择子模型 <strong>${escapeHtml(ev.model || '-')}</strong>，调用工具 <code>${escapeHtml(ev.tool || '-')}</code> 处理当前子目标。`;
    }
    if (ev.kind === 'format_breaker') {
        return `子模型 <strong>${escapeHtml(ev.model || '-')}</strong> 连续 ${ev.failures ?? 2} 次输出无法通过结构校验，已触发熔断并切换备用模型。`;
    }
    if (ev.kind === 'tool_finished') {
        return `工具执行完成，返回观测结果：<strong>${escapeHtml(ev.output || '')}</strong>`;
    }
    if (ev.kind === 'completed') {
        return `汇总有效证据得出回答：<strong>${escapeHtml(ev.answer || '')}</strong>`;
    }
    if (ev.kind === 'abstained') {
        return `因缺少充分依据选择弃答：${escapeHtml(ev.reason || '信息不足')}`;
    }
    return escapeHtml(ev.reason || '');
}

/* ==================== 评测批次 (Benchmark) ==================== */

async function submitBenchmarkRun() {
    const datasetId = document.getElementById('datasetInput').value.trim();
    const rawIds = document.getElementById('taskIdsInput').value.trim();
    const concurrency = parseInt(document.getElementById('concurrencyInput').value || '3', 10);
    const taskIds = rawIds ? rawIds.split(',').map(s => s.trim()).filter(Boolean) : [];

    const res = await fetch('/api/v1/runs', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
        body: JSON.stringify({
            datasetId,
            taskIds,
            profileId: 'demo-v1',
            strategyId: 'gaia-v1',
            maxConcurrency: concurrency
        })
    });
    if (!res.ok) return;
    const data = await res.json();
    if (data.runId) {
        document.getElementById('runIdInput').value = data.runId;
        setTimeout(loadBenchmarkRun, 600);
        setTimeout(loadBenchmarkRun, 2400);
    }
}

async function loadBenchmarkRun() {
    const runId = document.getElementById('runIdInput').value.trim();
    if (!runId) return;

    const [stRes, tasksRes] = await Promise.all([
        fetch(`/api/v1/runs/${runId}`),
        fetch(`/api/v1/runs/${runId}/tasks`)
    ]);
    if (!stRes.ok || !tasksRes.ok) return;
    const st = await stRes.json();
    const tasks = await tasksRes.json();

    const accText = st.accuracy === null ? '待评' : `${(st.accuracy * 100).toFixed(1)}%`;
    document.getElementById('metricsBox').innerHTML = `
    <div class="metric-box"><div class="m-label">计划 / 已评题数</div><div class="m-val">${st.scoredTasks} / ${st.totalTasks}</div></div>
    <div class="metric-box"><div class="m-label">评测覆盖率</div><div class="m-val">${(st.coverage * 100).toFixed(0)}%</div></div>
    <div class="metric-box"><div class="m-label">严格匹配正确</div><div class="m-val">${st.strictCorrect}</div></div>
    <div class="metric-box"><div class="m-label">当前准确率</div><div class="m-val">${accText}</div></div>
  `;

    const stateNameMap = {
        COMPLETED: ['已完成', 'ok'],
        RUNNING: ['执行中', 'run'],
        PENDING: ['排队中', ''],
        RETRY_WAIT: ['等待重试', ''],
        ABSTAINED: ['已弃答', ''],
        FAILED: ['失败', '']
    };

    const tbody = document.getElementById('benchTaskRows');
    tbody.innerHTML = '';
    tasks.forEach(t => {
        const [label, cls] = stateNameMap[t.state] || [t.state, ''];
        const scoreText = t.strictScore === null || t.strictScore === undefined
            ? '待评'
            : (t.strictScore === 1 ? '正确 (1)' : '错误 (0)');

        const tr = document.createElement('tr');
        tr.innerHTML = `
      <td><strong>${escapeHtml(t.externalId)}</strong></td>
      <td><span class="status-pill ${cls}">${label}</span></td>
      <td>${escapeHtml(t.answer ?? '—')}</td>
      <td>${scoreText}</td>
      <td style="text-align:right">
        <button class="ghost-btn" style="height:28px;padding:0 12px;font-size:12px"
          onclick="openBenchTaskTrace(${t.taskId}, '${escapeHtml(t.externalId)}')">查看轨迹</button>
      </td>
    `;
        tbody.appendChild(tr);
    });
}

function openBenchTaskTrace(taskId, externalId) {
    if (state.benchEs) state.benchEs.close();
    setBenchSubView('trace');
    document.getElementById('benchTraceHeader').innerHTML = `题目 <strong>${externalId}</strong> 的多智能体执行步骤`;
    const box = document.getElementById('benchTimeline');
    box.innerHTML = '<div class="empty-trace">正在加载轨迹…</div>';

    let idx = 0;
    const es = new EventSource(`/api/v1/tasks/${taskId}/events?after=0`);
    state.benchEs = es;

    es.onmessage = (e) => {
        const ev = JSON.parse(e.data);
        if (idx === 0) box.innerHTML = '';
        idx++;
        box.appendChild(buildStepCard(ev, idx));
        if (['completed', 'abstained', 'failed', 'cancelled'].includes(ev.kind)) {
            es.close();
        }
    };
}

function escapeHtml(str) {
    return String(str)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;');
}

// 初始化加载左侧历史会话列表，并播放欢迎语打字动效
playHeroTypewriter();
loadSessions();