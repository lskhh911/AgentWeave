const state = {
    section: 'chat',
    currentSessionId: null,
    currentSessionTitle: '新聊天',
    sessions: [],
    collapsedGroups: {}, // { [groupKey]: boolean }
    turns: [],           // [{ turnIndex, taskId, question, answerSnippet, attachmentCount, createdAt, domEl }]
    activeTurnIndex: 1,
    isWaitingReply: false,
    pendingAttachments: [], // [{ attachmentId, fileName, sizeBytes, uploading }]
    chatEs: null,
    benchEs: null,
    typingTimer: null,
    streamTimer: null,
    elapsedTimer: null,
    runtimeSettings: null,
    chatExecStyle: 'ORCHESTRA', // 'SINGLE' | 'ORCHESTRA'
    chatSingleModelId: null,
    chatMainModelId: null,
    chatSubModelIds: [],
    currentUser: null,
    authMode: 'login' // 'login' | 'register'
};

const HERO_GREETING = '我能帮你做些什么？';

/* ==================== 首页打字机问候动效 ==================== */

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
            const delay = 40 + Math.floor(Math.random() * 25);
            state.typingTimer = setTimeout(step, delay);
        } else {
            state.typingTimer = setTimeout(() => caretEl.classList.add('done'), 550);
        }
    };
    state.typingTimer = setTimeout(step, 120);
}

/* ==================== 轻量安全 Markdown 渲染器 ==================== */

function renderMarkdown(rawText) {
    if (!rawText) return '';

    // 1. 先提取 ``` 围栏代码块，防止内部换行或符号被误处理
    const codeBlocks = [];
    let working = String(rawText).replace(/```([a-zA-Z0-9_+-]*)\r?\n([\s\S]*?)```/g, (_, lang, code) => {
        const token = `@@CODEBLOCK_${codeBlocks.length}@@`;
        codeBlocks.push({ lang: lang || 'code', code: code.replace(/\n$/, '') });
        return token;
    });

    // 2. HTML 安全转义防 XSS
    working = escapeHtml(working);

    // 3. 行内格式：行内代码、粗体、斜体、安全链接
    working = working.replace(/`([^`\n]+)`/g, '<code class="inline-code">$1</code>');
    working = working.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    working = working.replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>');
    working = working.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g,
        '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>');

    // 4. 块级解析：标题、引用、无序列表、有序列表、段落
    const lines = working.split(/\r?\n/);
    const out = [];
    let inUl = false;
    let inOl = false;

    const closeLists = () => {
        if (inUl) { out.push('</ul>'); inUl = false; }
        if (inOl) { out.push('</ol>'); inOl = false; }
    };

    for (let rawLine of lines) {
        const trimmed = rawLine.trim();

        if (/^@@CODEBLOCK_\d+@@$/.test(trimmed)) {
            closeLists();
            out.push(trimmed);
            continue;
        }
        if (!trimmed) {
            closeLists();
            continue;
        }
        if (trimmed.startsWith('### ')) {
            closeLists();
            out.push(`<h3>${trimmed.slice(4)}</h3>`);
        } else if (trimmed.startsWith('## ')) {
            closeLists();
            out.push(`<h2>${trimmed.slice(3)}</h2>`);
        } else if (trimmed.startsWith('# ')) {
            closeLists();
            out.push(`<h1>${trimmed.slice(2)}</h1>`);
        } else if (trimmed.startsWith('&gt; ')) {
            closeLists();
            out.push(`<blockquote>${trimmed.slice(5)}</blockquote>`);
        } else if (/^[-*]\s+/.test(trimmed)) {
            if (inOl) { out.push('</ol>'); inOl = false; }
            if (!inUl) { out.push('<ul>'); inUl = true; }
            out.push(`<li>${trimmed.replace(/^[-*]\s+/, '')}</li>`);
        } else if (/^\d+\.\s+/.test(trimmed)) {
            if (inUl) { out.push('</ul>'); inUl = false; }
            if (!inOl) { out.push('<ol>'); inOl = true; }
            out.push(`<li>${trimmed.replace(/^\d+\.\s+/, '')}</li>`);
        } else {
            closeLists();
            out.push(`<p>${trimmed}</p>`);
        }
    }
    closeLists();

    let html = out.join('');

    // 5. 还原代码块并附上复制按钮
    html = html.replace(/@@CODEBLOCK_(\d+)@@/g, (_, idxStr) => {
        const blk = codeBlocks[Number(idxStr)];
        if (!blk) return '';
        const escapedCode = escapeHtml(blk.code);
        return `
          <div class="code-block">
            <div class="code-head">
              <span>${escapeHtml(blk.lang)}</span>
              <button class="copy-code-btn" onclick="copyCodeBlock(this)">复制</button>
            </div>
            <pre><code>${escapedCode}</code></pre>
          </div>`;
    });

    return html;
}

function copyCodeBlock(btn) {
    const codeEl = btn.closest('.code-block')?.querySelector('code');
    if (!codeEl) return;
    navigator.clipboard.writeText(codeEl.textContent || '');
    const prev = btn.textContent;
    btn.textContent = '已复制';
    setTimeout(() => { btn.textContent = prev; }, 1400);
}

/* ==================== 受控附件上传 ==================== */

async function handleFilesSelected(event) {
    const files = Array.from(event.target.files || []);
    event.target.value = '';
    if (!files.length) return;

    for (const file of files) {
        if (state.pendingAttachments.length >= 5) {
            alert('单次最多附加 5 个文件');
            break;
        }
        if (file.size > 5 * 1024 * 1024) {
            alert(`文件 "${file.name}" 超过 5MB 上限`);
            continue;
        }
        const tempId = 'temp_' + crypto.randomUUID();
        const item = { tempId, attachmentId: null, fileName: file.name, sizeBytes: file.size, uploading: true };
        state.pendingAttachments.push(item);
        renderAttachmentTray();

        try {
            const fd = new FormData();
            fd.append('file', file);
            const res = await fetch('/api/v1/attachments', { method: 'POST', body: fd });
            if (!res.ok) {
                const err = await res.json().catch(() => ({}));
                throw new Error(err.message || '上传失败');
            }
            const uploaded = await res.json();
            item.attachmentId = uploaded.attachmentId;
            item.fileName = uploaded.fileName;
            item.uploading = false;
        } catch (e) {
            alert(`附件上传失败: ${e.message}`);
            state.pendingAttachments = state.pendingAttachments.filter(x => x.tempId !== tempId);
        }
        renderAttachmentTray();
    }
}

function removePendingAttachment(tempId) {
    state.pendingAttachments = state.pendingAttachments.filter(x => x.tempId !== tempId);
    renderAttachmentTray();
}

function renderAttachmentTray() {
    const tray = document.getElementById('attachmentTray');
    if (!state.pendingAttachments.length) {
        tray.innerHTML = '';
        tray.classList.add('hidden');
        return;
    }
    tray.classList.remove('hidden');
    tray.innerHTML = state.pendingAttachments.map(a => {
        const sizeKb = Math.max(0.1, a.sizeBytes / 1024).toFixed(1) + ' KB';
        const statusText = a.uploading ? '上传中…' : sizeKb;
        return `
          <div class="att-chip">
            <span>📄 ${escapeHtml(a.fileName)}</span>
            <span class="att-size">${statusText}</span>
            <button class="att-remove" onclick="removePendingAttachment('${a.tempId}')" title="移除">&times;</button>
          </div>`;
    }).join('');
}

/* ==================== 导航与视图切换 ==================== */

function switchSection(section) {
    state.section = section;
    document.getElementById('chatSection').classList.toggle('hidden', section !== 'chat');
    document.getElementById('benchmarkSection').classList.toggle('hidden', section !== 'benchmark');
    document.getElementById('navBenchmark').classList.toggle('active', section === 'benchmark');
    document.getElementById('navNewChat').classList.toggle('active', section === 'chat' && !state.currentSessionId);
    renderSessionSidebar();
    if (section === 'benchmark') loadBenchmarkRun();
}

function setBenchSubView(view) {
    document.getElementById('benchOverviewBtn').classList.toggle('active', view === 'overview');
    document.getElementById('benchTraceBtn').classList.toggle('active', view === 'trace');
    document.getElementById('benchOverviewPane').classList.toggle('hidden', view !== 'overview');
    document.getElementById('benchTracePane').classList.toggle('hidden', view !== 'trace');
}

function stopActiveTimers() {
    if (state.chatEs) { state.chatEs.close(); state.chatEs = null; }
    if (state.streamTimer) { clearTimeout(state.streamTimer); state.streamTimer = null; }
    if (state.elapsedTimer) { clearInterval(state.elapsedTimer); state.elapsedTimer = null; }
}

function startNewChat() {
    stopActiveTimers();
    state.currentSessionId = null;
    state.currentSessionTitle = '新聊天';
    state.turns = [];
    state.activeTurnIndex = 1;
    state.isWaitingReply = false;
    state.pendingAttachments = [];
    renderAttachmentTray();
    renderTurnJumpRail();

    switchSection('chat');
    document.getElementById('chatSection').classList.add('is-empty');
    document.getElementById('messageStream').innerHTML = '';
    document.getElementById('sendBtn').disabled = false;

    const input = document.getElementById('promptInput');
    input.value = '';
    input.focus();
    playHeroTypewriter();
}

function quickFill(text) {
    document.getElementById('promptInput').value = text;
    handleSend();
}

/* ==================== 左侧会话列表：按最近与日期分组 + 折叠历史旧对话 ==================== */

async function loadSessions() {
    const res = await fetch('/api/v1/sessions');
    if (!res.ok) return;
    state.sessions = await res.json();
    renderSessionSidebar();
}

function classifySessionGroup(isoStr, indexInList) {
    const dt = isoStr ? new Date(isoStr) : new Date();
    const validDt = isNaN(dt.getTime()) ? new Date() : dt;

    const now = new Date();
    const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate());
    const itemDayStart = new Date(validDt.getFullYear(), validDt.getMonth(), validDt.getDate());
    const diffDays = Math.round((todayStart - itemDayStart) / 86400000);

    const mm = String(validDt.getMonth() + 1).padStart(2, '0');
    const dd = String(validDt.getDate()).padStart(2, '0');
    const hh = String(validDt.getHours()).padStart(2, '0');
    const mi = String(validDt.getMinutes()).padStart(2, '0');

    // 超过 7 天，或列表排在第 12 条之后的较早对话，统一归入默认折叠的「更早对话」
    if (diffDays >= 7 || (diffDays >= 2 && indexInList >= 12)) {
        const yearPrefix = validDt.getFullYear() !== now.getFullYear() ? `${validDt.getFullYear()}/` : '';
        return {
            key: 'older_archive',
            label: '更早对话',
            defaultCollapsed: true,
            itemRightMeta: `${yearPrefix}${mm}/${dd}`
        };
    }

    if (diffDays <= 0) {
        return {
            key: 'today',
            label: '最近 · 今天',
            defaultCollapsed: false,
            itemRightMeta: `${hh}:${mi}`
        };
    }

    if (diffDays === 1) {
        return {
            key: 'yesterday',
            label: `昨天 · ${Number(mm)}月${Number(dd)}日`,
            defaultCollapsed: indexInList >= 10,
            itemRightMeta: `${hh}:${mi}`
        };
    }

    return {
        key: `day_${validDt.getFullYear()}_${mm}_${dd}`,
        label: `${Number(mm)}月${Number(dd)}日`,
        defaultCollapsed: indexInList >= 10,
        itemRightMeta: `${hh}:${mi}`
    };
}

function renderSessionSidebar() {
    const box = document.getElementById('sessionList');
    if (!box) return;
    box.innerHTML = '';

    if (!state.sessions || state.sessions.length === 0) {
        return;
    }

    const groupsMap = new Map();
    state.sessions.forEach((s, idx) => {
        const g = classifySessionGroup(s.updatedAt || s.createdAt, idx);
        if (!groupsMap.has(g.key)) {
            groupsMap.set(g.key, {
                key: g.key,
                label: g.label,
                defaultCollapsed: g.defaultCollapsed,
                items: []
            });
        }
        groupsMap.get(g.key).items.push({ session: s, rightMeta: g.itemRightMeta });
    });

    for (const grp of groupsMap.values()) {
        const hasActiveChild = state.section === 'chat' && grp.items.some(x => x.session.sessionId === state.currentSessionId);
        const isCollapsed = hasActiveChild
            ? false
            : (grp.key in state.collapsedGroups ? state.collapsedGroups[grp.key] : grp.defaultCollapsed);

        const grpEl = document.createElement('div');
        grpEl.className = 'session-group' + (isCollapsed ? ' collapsed' : '');

        const headerBtn = document.createElement('button');
        headerBtn.type = 'button';
        headerBtn.className = 'session-group-header';
        headerBtn.innerHTML = `
          <span class="sg-title-wrap">
            <span class="sg-chevron">▾</span>
            <span>${escapeHtml(grp.label)}</span>
          </span>
          <span class="sg-count">${grp.items.length}</span>
        `;
        headerBtn.onclick = () => {
            const nextState = !grpEl.classList.contains('collapsed');
            state.collapsedGroups[grp.key] = nextState;
            grpEl.classList.toggle('collapsed', nextState);
        };
        grpEl.appendChild(headerBtn);

        const listWrap = document.createElement('div');
        listWrap.className = 'session-group-items';

        grp.items.forEach(({ session: s, rightMeta }) => {
            const item = document.createElement('div');
            const isActive = state.section === 'chat' && s.sessionId === state.currentSessionId;
            item.className = 'session-item' + (isActive ? ' active' : '');
            item.innerHTML = `
              <span class="session-item-title">${escapeHtml(s.title)}</span>
              <span class="session-item-date">${escapeHtml(rightMeta)}</span>
            `;
            item.onclick = () => openSession(s.sessionId, s.title);
            listWrap.appendChild(item);
        });

        grpEl.appendChild(listWrap);
        box.appendChild(grpEl);
    }
}

async function openSession(sessionId, title) {
    stopActiveTimers();
    state.currentSessionId = sessionId;
    state.currentSessionTitle = title || '对话';
    state.isWaitingReply = false;
    document.getElementById('sendBtn').disabled = false;

    switchSection('chat');
    document.getElementById('navNewChat').classList.remove('active');
    document.getElementById('currentSessionTitle').textContent = state.currentSessionTitle;

    await renderHistoricalMessages();
}

function parseUserDisplayContent(raw) {
    const attachmentNames = [];
    const cleaned = String(raw || '').replace(/\[附件:\s*([^\]]+)\]/g, (_, name) => {
        attachmentNames.push(name.trim());
        return '';
    }).trim();
    return { text: cleaned, attachmentNames };
}

function stripMarkdownForPreview(md) {
    return String(md || '')
        .replace(/```[\s\S]*?```/g, '[代码片段]')
        .replace(/[#>*`_~]/g, '')
        .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
        .replace(/\s+/g, ' ')
        .trim();
}

function formatChineseTimestamp(isoStr) {
    const dt = isoStr ? new Date(isoStr) : new Date();
    const d = isNaN(dt.getTime()) ? new Date() : dt;
    const yyyy = d.getFullYear();
    const mm = d.getMonth() + 1;
    const dd = d.getDate();
    const hh = String(d.getHours()).padStart(2, '0');
    const mi = String(d.getMinutes()).padStart(2, '0');
    return `${yyyy}年${mm}月${dd}日 ${hh}:${mi}`;
}

/* ==================== 左侧中间：多轮对话短长条选择器 + 悬浮预览卡 ==================== */

function renderTurnJumpRail() {
    const rail = document.getElementById('turnJumpRail');
    const preview = document.getElementById('turnJumpPreview');
    if (!rail || !preview) return;

    preview.classList.add('hidden');
    if (!state.turns || state.turns.length === 0) {
        rail.innerHTML = '';
        rail.classList.add('hidden');
        return;
    }

    rail.classList.remove('hidden');
    rail.innerHTML = '';
    const total = state.turns.length;

    state.turns.forEach((turn) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'turn-bar-btn' + (turn.turnIndex === state.activeTurnIndex ? ' is-active' : '');
        btn.dataset.turnIdx = String(turn.turnIndex);
        btn.setAttribute('aria-label', `跳转到第 ${turn.turnIndex} 轮对话`);
        btn.innerHTML = '<span class="turn-bar"></span>';

        btn.onclick = () => {
            state.activeTurnIndex = turn.turnIndex;
            updateActiveTurnBarHighlight();
            if (turn.domEl) {
                turn.domEl.scrollIntoView({ behavior: 'smooth', block: 'start' });
            }
        };

        btn.onmouseenter = () => showTurnJumpPreview(btn, turn, total);
        btn.onmouseleave = () => preview.classList.add('hidden');

        rail.appendChild(btn);
    });
}

function updateActiveTurnBarHighlight() {
    const rail = document.getElementById('turnJumpRail');
    if (!rail) return;
    rail.querySelectorAll('.turn-bar-btn').forEach(btn => {
        btn.classList.toggle('is-active', Number(btn.dataset.turnIdx) === state.activeTurnIndex);
    });
}

function showTurnJumpPreview(btnEl, turn, total) {
    const preview = document.getElementById('turnJumpPreview');
    const pane = document.getElementById('conversationPane');
    if (!preview || !pane) return;

    const { text: cleanQ, attachmentNames } = parseUserDisplayContent(turn.question);
    const titleText = attachmentNames.length > 0
        ? `${attachmentNames.length} 个附件 · ${cleanQ || attachmentNames[0]}`
        : (cleanQ || `第 ${turn.turnIndex} 轮对话`);

    const snippetText = turn.answerSnippet
        ? turn.answerSnippet
        : (state.isWaitingReply && turn.turnIndex === total ? '正在思考并生成回答中…' : cleanQ);

    preview.innerHTML = `
      <div class="tjp-title">${escapeHtml(titleText)}</div>
      <div class="tjp-snippet">${escapeHtml(snippetText || '—')}</div>
      <div class="tjp-footer">
        <span>${turn.turnIndex}/${total}</span>
        <span>${escapeHtml(formatChineseTimestamp(turn.createdAt))}</span>
      </div>
    `;
    preview.classList.remove('hidden');

    // 将预览卡片与当前悬停的短长条垂直居中对齐，并限制在可视区内部防止越界
    const paneRect = pane.getBoundingClientRect();
    const btnRect = btnEl.getBoundingClientRect();
    const cardHeight = preview.offsetHeight || 110;
    let topPx = (btnRect.top - paneRect.top) + (btnRect.height / 2) - (cardHeight / 2);
    topPx = Math.max(12, Math.min(paneRect.height - cardHeight - 16, topPx));
    preview.style.top = `${topPx}px`;
}

function bindStreamScrollSync() {
    const stream = document.getElementById('messageStream');
    if (!stream || stream.dataset.scrollBound === '1') return;
    stream.dataset.scrollBound = '1';

    stream.addEventListener('scroll', () => {
        if (!state.turns || state.turns.length <= 1) return;
        const streamRect = stream.getBoundingClientRect();
        const anchorY = streamRect.top + 130;
        let currentIdx = state.turns[0].turnIndex;

        for (const t of state.turns) {
            if (!t.domEl) continue;
            const r = t.domEl.getBoundingClientRect();
            if (r.top <= anchorY) {
                currentIdx = t.turnIndex;
            } else {
                break;
            }
        }
        if (currentIdx !== state.activeTurnIndex) {
            state.activeTurnIndex = currentIdx;
            updateActiveTurnBarHighlight();
        }
    }, { passive: true });
}

async function renderHistoricalMessages() {
    if (!state.currentSessionId) return;
    const res = await fetch(`/api/v1/sessions/${state.currentSessionId}/messages?limit=200`);
    if (!res.ok) return;
    const msgs = await res.json();

    const chatSec = document.getElementById('chatSection');
    if (msgs.length === 0) {
        chatSec.classList.add('is-empty');
        state.turns = [];
        renderTurnJumpRail();
        return;
    }
    chatSec.classList.remove('is-empty');

    const stream = document.getElementById('messageStream');
    bindStreamScrollSync();

    const inner = document.createElement('div');
    inner.className = 'message-inner';
    inner.id = 'messageInner';

    const turns = [];
    const turnByTaskId = new Map();

    msgs.forEach(m => {
        if (m.speaker === 'user') {
            const userDom = createUserMessageDom(m.content);
            const { attachmentNames } = parseUserDisplayContent(m.content);
            const turnObj = {
                turnIndex: turns.length + 1,
                question: m.content,
                answerSnippet: '',
                attachmentCount: attachmentNames.length,
                createdAt: m.createdAt,
                taskId: m.taskId,
                domEl: userDom
            };
            turns.push(turnObj);
            turnByTaskId.set(m.taskId, turnObj);
            inner.appendChild(userDom);
        } else {
            const matchedTurn = turnByTaskId.get(m.taskId) || turns[turns.length - 1];
            if (matchedTurn) {
                matchedTurn.answerSnippet = stripMarkdownForPreview(m.content).slice(0, 140);
            }
            inner.appendChild(createHistoricalAssistantDom(
                m.taskId,
                m.content,
                matchedTurn ? matchedTurn.question : '',
                m.createdAt
            ));
        }
    });

    stream.innerHTML = '';
    stream.appendChild(inner);
    stream.scrollTop = stream.scrollHeight;

    state.turns = turns;
    state.activeTurnIndex = turns.length > 0 ? turns[turns.length - 1].turnIndex : 1;
    renderTurnJumpRail();
}

function createUserMessageDom(rawContent) {
    const { text, attachmentNames } = parseUserDisplayContent(rawContent);
    const row = document.createElement('div');
    row.className = 'msg-row user';

    if (attachmentNames.length > 0) {
        const badges = document.createElement('div');
        badges.className = 'user-file-badges';
        badges.innerHTML = attachmentNames.map(n => `<span class="user-file-badge">📄 ${escapeHtml(n)}</span>`).join('');
        row.appendChild(badges);
    }

    const bubble = document.createElement('div');
    bubble.className = 'bubble';
    bubble.textContent = text;
    row.appendChild(bubble);
    return row;
}

/* ==================== DeepSeek Harness 风格思考过程组件 ==================== */

const HARNESS_CHEVRON_SVG = `<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2"><polyline points="6 9 12 15 18 9" stroke-linecap="round" stroke-linejoin="round"/></svg>`;

function getStepVisualMeta(ev) {
    if (ev.kind === 'context') {
        return { icon: '📥', label: '上下文注入', target: ev.target || 'runtime-context' };
    }
    if (ev.kind === 'thinking') {
        return { icon: '⚛', label: '思考', thought: ev.thought || '' };
    }
    if (ev.kind === 'delegated') {
        if (ev.tool === 'direct_completion') {
            return null; // 单模型模式不额外渲染冗余委派行，直接展示思考链与工具调用
        }
        const desc = ev.target ? `${ev.model} · ${ev.target}` : `${ev.model} (${ev.tool || 'auto'})`;
        return { icon: '⇄', label: '委派子代理', target: desc };
    }
    if (ev.kind === 'tool_started' || ev.kind === 'tool_finished') {
        const rawTool = String(ev.tool || 'tool');
        if (rawTool === 'GoogleSearchAction' || rawTool.toLowerCase().includes('search')) {
            return { icon: '🌐', label: '网页搜索', toolName: rawTool, target: ev.target || '联网检索' };
        }
        if (rawTool === 'ExtractUrlContentAction' || rawTool.toLowerCase().includes('url')) {
            return { icon: '📄', label: '网页获取', toolName: rawTool, target: ev.target || '读取网页正文', isUrl: true };
        }
        if (rawTool === 'ExecuteCodeAction' || rawTool.toLowerCase().includes('code')) {
            return { icon: '>_', label: '代码执行', toolName: rawTool, target: ev.target || 'Python 计算' };
        }
        if (rawTool === 'ImageAnalysisAction' || rawTool.toLowerCase().includes('image')) {
            return { icon: '🖼', label: '图像解析', toolName: rawTool, target: ev.target || '视觉理解' };
        }
        return { icon: '🔧', label: '调用工具', toolName: rawTool, target: ev.target || '' };
    }
    if (ev.kind === 'format_breaker') {
        return { icon: '⚠', label: '熔断换路', target: `${ev.model || '子模型'} 输出格式异常，自动切换备用模型` };
    }
    if (ev.kind === 'abstained') {
        return { icon: '⊘', label: '证据不足弃答', target: ev.reason || '' };
    }
    return { icon: '•', label: '状态更新', target: ev.reason || ev.kind };
}

function attachToolObservationDom(rowEl, outputText) {
    if (!rowEl || !outputText) return;
    const statusTag = rowEl.querySelector('[data-role="tool-status"]');
    if (statusTag) {
        statusTag.textContent = '已完成';
        statusTag.classList.add('done');
    }
    let obsBox = rowEl.querySelector('.ds-tool-obs');
    if (!obsBox) {
        obsBox = document.createElement('div');
        obsBox.className = 'ds-tool-obs clamped';
        obsBox.title = '点击展开或收起完整返回结果';
        obsBox.onclick = (e) => {
            e.stopPropagation();
            obsBox.classList.toggle('clamped');
        };
        rowEl.appendChild(obsBox);
    }
    obsBox.innerHTML = `<span class="ds-obs-prefix">返回结果：</span><span>${escapeHtml(String(outputText))}</span>`;
}

function appendOrUpdateHarnessStep(harnessEl, ev, tracker) {
    if (['completed', 'cancelled', 'failed'].includes(ev.kind)) {
        tracker.activeThoughtRow = null;
        if (ev.kind === 'failed' && ev.reason) {
            const list = harnessEl.querySelector('[data-role="steps-list"]');
            const errRow = document.createElement('div');
            errRow.className = 'ds-step-row';
            errRow.innerHTML = `
              <div class="ds-step-main">
                <span class="ds-step-icon">!</span>
                <span class="ds-step-label">执行异常</span>
                <span class="ds-step-dot">·</span>
                <span class="ds-step-target">${escapeHtml(ev.reason)}</span>
              </div>`;
            list?.appendChild(errRow);
        }
        return;
    }

    const list = harnessEl.querySelector('[data-role="steps-list"]');
    const viewport = harnessEl.querySelector('[data-role="steps-viewport"]');
    if (!list || !viewport) return;

    const meta = getStepVisualMeta(ev);
    if (!meta) return;

    const boot = list.querySelector('[data-role="boot-step"]');
    if (boot) boot.remove();

    // 连续到达的 thinking 事件自动无缝拼接到同一个「思考」段落中！只有中间穿插了工具调用后，下一段思考才另起新块
    if (ev.kind === 'thinking') {
        const piece = String(meta.thought || '');
        if (!piece.trim()) return;

        if (tracker.activeThoughtRow) {
            const bodyEl = tracker.activeThoughtRow.querySelector('.ds-thought-body');
            const previewSpan = tracker.activeThoughtRow.querySelector('[data-role="thought-preview"]');
            if (bodyEl) {
                const prevText = bodyEl.dataset.rawText || bodyEl.textContent || '';
                // 流式分片直接无缝拼接；若是不同代理轮次的整段思考且末尾无换行则补换行
                const needsSep = prevText && !/\s$/.test(prevText) && !/^\s/.test(piece) && prevText.length > 260 && piece.length > 80 && /^[A-Z\u4e00-\u9fa5]/.test(piece) && /[。.!?\n]$/.test(prevText);
                const merged = prevText + (needsSep ? '\n' : '') + piece;
                bodyEl.dataset.rawText = merged;
                bodyEl.textContent = merged.trimStart();
                if (previewSpan) {
                    const oneLine = merged.replace(/\s+/g, ' ').trim();
                    previewSpan.textContent = '· ' + oneLine.slice(0, 92) + (oneLine.length > 92 ? '…' : '');
                }
            }
            autoScrollStepsViewport(viewport);
            return;
        }

        // 若之前已经有过「思考 -> 工具调用」，把工具调用之前的那一整块旧思考收起为单行，当前新思考展开
        list.querySelectorAll('.ds-step-row.is-thought').forEach(prev => {
            prev.classList.add('thought-collapsed');
            prev.querySelector('[data-role="thought-preview"]')?.classList.remove('hidden');
        });

        const trimmedStart = piece.trimStart();
        const oneLine = trimmedStart.replace(/\s+/g, ' ').slice(0, 92) + (trimmedStart.length > 92 ? '…' : '');

        const row = document.createElement('div');
        row.className = 'ds-step-row is-thought';
        row.innerHTML = `
          <div class="ds-step-main clickable" title="点击展开或折叠该段思考">
            <span class="ds-step-icon">${meta.icon}</span>
            <span class="ds-step-label">思考</span>
            <span class="ds-step-target hidden" data-role="thought-preview">· ${escapeHtml(oneLine)}</span>
          </div>
          <div class="ds-thought-body"></div>
        `;
        const bodyEl = row.querySelector('.ds-thought-body');
        bodyEl.dataset.rawText = piece;
        bodyEl.textContent = trimmedStart;

        row.querySelector('.ds-step-main').onclick = () => {
            const collapsed = row.classList.toggle('thought-collapsed');
            row.querySelector('[data-role="thought-preview"]').classList.toggle('hidden', !collapsed);
        };
        list.appendChild(row);
        tracker.activeThoughtRow = row;
        autoScrollStepsViewport(viewport);
        return;
    }

    // 一旦发生工具调用或子代理委派，打断当前连续思考块（使工具返回后的推理成为工具下方的新思考块）
    if (ev.kind !== 'context') {
        tracker.activeThoughtRow = null;
    }

    // 若是 tool_finished，把工具返回结果直接醒目显示在对应的 tool_started 行下方！
    if (ev.kind === 'tool_finished') {
        tracker.completedActions.add(meta.label);
        const matchKey = `${ev.round || 0}:${ev.step || 0}:${ev.tool || ''}`;
        const fallbackKey = `${ev.round || 0}:${ev.tool || ''}`;
        const pendingRow = tracker.pendingToolRows.get(matchKey) || tracker.pendingToolRows.get(fallbackKey);
        if (pendingRow) {
            attachToolObservationDom(pendingRow, ev.output || '(无输出)');
            autoScrollStepsViewport(viewport);
            return;
        }
    }

    // 渲染工具调用（含工具名 + 参数 + 运行状态）或上下文注入 / 委派子代理行
    const row = document.createElement('div');
    row.className = 'ds-step-row';

    let targetHtml = escapeHtml(meta.target || '');
    if (meta.isUrl && /^https?:\/\//i.test(String(meta.target || '').trim())) {
        const safeUrl = escapeHtml(String(meta.target).trim());
        targetHtml = `<a href="${safeUrl}" target="_blank" rel="noopener noreferrer" onclick="event.stopPropagation()">${safeUrl}</a>`;
    }

    const isToolRow = ev.kind === 'tool_started' || ev.kind === 'tool_finished';
    const toolBadgeHtml = (isToolRow && meta.toolName)
        ? `<code class="ds-tool-code">${escapeHtml(meta.toolName)}</code>`
        : '';
    const runningBadgeHtml = ev.kind === 'tool_started'
        ? `<span class="ds-tool-status" data-role="tool-status">执行中…</span>`
        : (ev.kind === 'tool_finished' ? `<span class="ds-tool-status done" data-role="tool-status">已完成</span>` : '');

    row.innerHTML = `
      <div class="ds-step-main">
        <span class="ds-step-icon">${escapeHtml(meta.icon)}</span>
        <span class="ds-step-label">${escapeHtml(meta.label)}</span>
        ${toolBadgeHtml}
        ${targetHtml ? `<span class="ds-step-dot">·</span><span class="ds-step-target">${targetHtml}</span>` : ''}
        ${runningBadgeHtml}
      </div>
    `;

    if (ev.kind === 'tool_started') {
        tracker.pendingToolRows.set(`${ev.round || 0}:${ev.step || 0}:${ev.tool || ''}`, row);
        tracker.pendingToolRows.set(`${ev.round || 0}:${ev.tool || ''}`, row);
    } else if (ev.kind === 'tool_finished') {
        attachToolObservationDom(row, ev.output || '(无输出)');
    }

    list.appendChild(row);
    autoScrollStepsViewport(viewport);
}

function autoScrollStepsViewport(viewport) {
    if (!viewport) return;
    requestAnimationFrame(() => {
        viewport.scrollTop = viewport.scrollHeight;
    });
}

function buildRunningHeadline(ev, tracker) {
    const doneList = Array.from(tracker.completedActions);
    const prefixMap = {
        '网页搜索': '已搜索网页',
        '网页获取': '已访问网页',
        '运行命令': '执行了命令',
        '图像解析': '已解析图像'
    };
    const donePhrases = doneList.map(k => prefixMap[k]).filter(Boolean);

    if (ev.kind === 'tool_started') {
        const meta = getStepVisualMeta(ev);
        return `正在${meta.label}${meta.target ? ' · ' + meta.target : ''}`;
    }
    if (ev.kind === 'thinking') {
        if (donePhrases.length > 0) {
            return `${donePhrases.join('，')}，正在思考下一步`;
        }
        const oneLine = String(ev.thought || '').replace(/\s+/g, ' ').trim();
        return oneLine ? `思考中 · ${oneLine.slice(0, 48)}${oneLine.length > 48 ? '…' : ''}` : '正在深度思考…';
    }
    if (ev.kind === 'tool_finished') {
        return donePhrases.length > 0 ? `${donePhrases.join('，')}，正在思考下一步` : '已获取工具结果，正在汇总…';
    }
    if (ev.kind === 'delegated') {
        if (ev.tool === 'direct_completion') {
            return `正在调用 ${ev.model || '模型'} 思考生成…`;
        }
        return `正在调度 ${ev.model || '子代理'}${ev.target ? ' · ' + ev.target : ''}`;
    }
    if (ev.kind === 'format_breaker') {
        return `${ev.model || '子模型'} 格式异常，正在自动换路重试…`;
    }
    return null;
}

const REPLY_ACTION_ICONS = {
    copy: `<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><rect x="8" y="8" width="12" height="12" rx="2.4"/><path d="M16 8V6.4A2.4 2.4 0 0 0 13.6 4H6.4A2.4 2.4 0 0 0 4 6.4v7.2A2.4 2.4 0 0 0 6.4 16H8"/></svg>`,
    check: `<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"/></svg>`,
    like: `<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="M7 10v11"/><path d="M15 5.88 14 10h5.83a2 2 0 0 1 1.92 2.56l-2.33 8A2 2 0 0 1 17.5 22H4a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2h2.76a2 2 0 0 0 1.79-1.11L12 2a3.13 3.13 0 0 1 3 3.88Z"/></svg>`,
    dislike: `<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="M17 14V3"/><path d="M9 18.12 10 14H4.17a2 2 0 0 1-1.92-2.56l2.33-8A2 2 0 0 1 6.5 2H20a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-2.76a2 2 0 0 0-1.79 1.11L12 22a3.13 3.13 0 0 1-3-3.88Z"/></svg>`,
    share: `<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><line x1="3.5" y1="12" x2="10.5" y2="12"/><line x1="10.5" y1="12" x2="15.8" y2="7.2"/><line x1="10.5" y1="12" x2="15.8" y2="16.8"/><circle cx="17.8" cy="5.8" r="2.2"/><circle cx="17.8" cy="18.2" r="2.2"/></svg>`
};

function formatReplyBarTime(isoStr) {
    const dt = isoStr ? new Date(isoStr) : new Date();
    const d = isNaN(dt.getTime()) ? new Date() : dt;
    const now = new Date();
    const sameDay = d.getFullYear() === now.getFullYear()
        && d.getMonth() === now.getMonth()
        && d.getDate() === now.getDate();
    const hh = String(d.getHours()).padStart(2, '0');
    const mi = String(d.getMinutes()).padStart(2, '0');
    if (sameDay) {
        return `${hh}:${mi}`;
    }
    const mm = String(d.getMonth() + 1).padStart(2, '0');
    const dd = String(d.getDate()).padStart(2, '0');
    return `${mm}-${dd} ${hh}:${mi}`;
}

function createTurnFooterActionsDom(taskId, answerText, questionText, finishedIso) {
    const bar = document.createElement('div');
    bar.className = 'reply-action-bar';

    const fbKey = taskId ? `aw_fb_${taskId}` : null;
    const savedVote = fbKey ? localStorage.getItem(fbKey) : null;

    const timeShort = formatReplyBarTime(finishedIso);
    const timeFull = formatChineseTimestamp(finishedIso);

    bar.innerHTML = `
      <button type="button" class="ra-btn" data-act="copy" title="复制回答">${REPLY_ACTION_ICONS.copy}</button>
      <button type="button" class="ra-btn ${savedVote === 'up' ? 'liked' : ''}" data-act="like" title="有帮助">${REPLY_ACTION_ICONS.like}</button>
      <button type="button" class="ra-btn ${savedVote === 'down' ? 'disliked' : ''}" data-act="dislike" title="不够准确">${REPLY_ACTION_ICONS.dislike}</button>
      <button type="button" class="ra-btn" data-act="share" title="分享本轮对话">${REPLY_ACTION_ICONS.share}</button>
      <span class="ra-time" title="${escapeHtml(timeFull)}">${escapeHtml(timeShort)}</span>
      <span class="ra-toast hidden" data-role="toast"></span>
    `;

    const copyBtn = bar.querySelector('[data-act="copy"]');
    const likeBtn = bar.querySelector('[data-act="like"]');
    const dislikeBtn = bar.querySelector('[data-act="dislike"]');
    const shareBtn = bar.querySelector('[data-act="share"]');
    const toastEl = bar.querySelector('[data-role="toast"]');

    const flashToast = (msg) => {
        if (!toastEl) return;
        toastEl.textContent = msg;
        toastEl.classList.remove('hidden');
        clearTimeout(bar._toastTimer);
        bar._toastTimer = setTimeout(() => toastEl.classList.add('hidden'), 1600);
    };

    copyBtn.onclick = async () => {
        try {
            await navigator.clipboard.writeText(answerText || '');
            copyBtn.innerHTML = REPLY_ACTION_ICONS.check;
            copyBtn.classList.add('copied');
            setTimeout(() => {
                copyBtn.innerHTML = REPLY_ACTION_ICONS.copy;
                copyBtn.classList.remove('copied');
            }, 1400);
        } catch (_) {}
    };

    likeBtn.onclick = () => {
        const nextLiked = !likeBtn.classList.contains('liked');
        likeBtn.classList.toggle('liked', nextLiked);
        dislikeBtn.classList.remove('disliked');
        if (fbKey) {
            if (nextLiked) localStorage.setItem(fbKey, 'up');
            else localStorage.removeItem(fbKey);
        }
    };

    dislikeBtn.onclick = () => {
        const nextDisliked = !dislikeBtn.classList.contains('disliked');
        dislikeBtn.classList.toggle('disliked', nextDisliked);
        likeBtn.classList.remove('liked');
        if (fbKey) {
            if (nextDisliked) localStorage.setItem(fbKey, 'down');
            else localStorage.removeItem(fbKey);
        }
    };

    shareBtn.onclick = async () => {
        const { text: cleanQ } = parseUserDisplayContent(questionText || '');
        const shareBlock = cleanQ
            ? `> ${cleanQ}\n\n${answerText || ''}\n\n— 来自 AgentWeave (${timeFull})`
            : `${answerText || ''}\n\n— 来自 AgentWeave (${timeFull})`;

        if (navigator.share) {
            try {
                await navigator.share({ title: cleanQ || 'AgentWeave 对话分享', text: shareBlock });
                return;
            } catch (_) {}
        }
        try {
            await navigator.clipboard.writeText(shareBlock);
            flashToast('已复制分享内容');
        } catch (_) {}
    };

    return bar;
}

function createHistoricalAssistantDom(taskId, content, questionText = '', createdAtIso = '') {
    const row = document.createElement('div');
    row.className = 'msg-row assistant';

    const harness = document.createElement('div');
    harness.className = 'ds-harness is-done is-folded';
    harness.innerHTML = `
      <button type="button" class="ds-harness-toggle">
        <span class="ds-chevron">${HARNESS_CHEVRON_SVG}</span>
        <span class="ds-summary-viewport"><span class="ds-summary-line" data-role="summary">思考过程</span></span>
      </button>
      <div class="ds-steps-viewport" data-role="steps-viewport">
        <div class="ds-steps-list" data-role="steps-list"></div>
      </div>
    `;

    let loaded = false;
    harness.querySelector('.ds-harness-toggle').onclick = () => {
        harness.classList.toggle('is-folded');
        if (!loaded) {
            loaded = true;
            populateHistoricalHarness(taskId, harness);
        }
    };
    row.appendChild(harness);

    const bubble = document.createElement('div');
    bubble.className = 'bubble md-body';
    bubble.innerHTML = renderMarkdown(content);
    row.appendChild(bubble);

    row.appendChild(createTurnFooterActionsDom(taskId, content, questionText, createdAtIso));
    return row;
}

function populateHistoricalHarness(taskId, harnessEl) {
    const list = harnessEl.querySelector('[data-role="steps-list"]');
    const summaryEl = harnessEl.querySelector('[data-role="summary"]');
    list.innerHTML = `<div class="ds-step-row"><div class="ds-step-main"><span class="ds-step-icon">⋯</span><span class="ds-step-label">正在加载思考记录…</span></div></div>`;

    const tracker = { pendingToolRows: new Map(), completedActions: new Set(), activeThoughtRow: null };
    const es = new EventSource(`/api/v1/tasks/${taskId}/events?after=0`);
    let count = 0;

    es.onmessage = (e) => {
        const ev = JSON.parse(e.data);
        if (count === 0) list.innerHTML = '';
        count++;
        appendOrUpdateHarnessStep(harnessEl, ev, tracker);
        if (['completed', 'abstained', 'failed', 'cancelled'].includes(ev.kind)) {
            // 折叠所有思考行中较早的，保留最后一段思考展开方便阅读
            const thoughts = list.querySelectorAll('.ds-step-row.is-thought');
            if (thoughts.length > 0) {
                thoughts[thoughts.length - 1].classList.remove('thought-collapsed');
                thoughts[thoughts.length - 1].querySelector('[data-role="thought-preview"]')?.classList.add('hidden');
            }
            summaryEl.textContent = `思考过程（共 ${Math.max(1, count - 1)} 步）`;
            es.close();
        }
    };
    es.onerror = () => es.close();
}

/* ==================== 底部单一模型 / Orchestra 编排选择器 ==================== */

function syncComposerSelectionWithSettings(cfg) {
    const models = (cfg && cfg.models) || [];
    const validIds = new Set(models.map(m => m.id));

    if (models.length === 0) {
        state.chatSingleModelId = null;
        state.chatMainModelId = null;
        state.chatSubModelIds = [];
        renderComposerModelSelector();
        return;
    }

    const defaultMain = validIds.has(cfg.mainEndpointId) ? cfg.mainEndpointId : models[0].id;
    const defaultSubs = (cfg.subEndpointIds || []).filter(id => validIds.has(id));

    if (!validIds.has(state.chatSingleModelId)) {
        state.chatSingleModelId = defaultMain;
    }
    if (!validIds.has(state.chatMainModelId)) {
        state.chatMainModelId = defaultMain;
    }
    const keptSubs = (state.chatSubModelIds || []).filter(id => validIds.has(id));
    state.chatSubModelIds = keptSubs.length > 0
        ? keptSubs
        : (defaultSubs.length > 0 ? defaultSubs : [state.chatMainModelId]);

    renderComposerModelSelector();
}

function setChatExecStyle(style) {
    state.chatExecStyle = style === 'SINGLE' ? 'SINGLE' : 'ORCHESTRA';
    document.getElementById('modeSingleBtn')?.classList.toggle('active', state.chatExecStyle === 'SINGLE');
    document.getElementById('modeOrchestraBtn')?.classList.toggle('active', state.chatExecStyle === 'ORCHESTRA');
    renderComposerModelSelector();
}

function toggleComposerModelPopover(ev) {
    if (ev) ev.stopPropagation();
    const pop = document.getElementById('composerModelPopover');
    if (!pop) return;
    const willOpen = pop.classList.contains('hidden');
    if (willOpen) {
        renderComposerModelPopoverBody();
        pop.classList.remove('hidden');
    } else {
        pop.classList.add('hidden');
    }
}

function closeComposerModelPopover() {
    document.getElementById('composerModelPopover')?.classList.add('hidden');
}

function openSettingsModalFromPopover() {
    closeComposerModelPopover();
    openSettingsModal();
}

function selectComposerSingleModel(id) {
    state.chatSingleModelId = id;
    renderComposerModelSelector();
    closeComposerModelPopover();
}

function selectComposerMainModel(id) {
    state.chatMainModelId = id;
    if (!state.chatSubModelIds.includes(id) && state.chatSubModelIds.length === 0) {
        state.chatSubModelIds = [id];
    }
    renderComposerModelSelector();
}

function toggleComposerSubModel(id) {
    const set = new Set(state.chatSubModelIds || []);
    if (set.has(id)) {
        if (set.size <= 1) {
            return; // Orchestra 模式至少保留 1 个子 Agent
        }
        set.delete(id);
    } else {
        set.add(id);
    }
    state.chatSubModelIds = Array.from(set);
    renderComposerModelSelector();
}

function renderComposerModelSelector() {
    const dot = document.getElementById('composerModelDot');
    const label = document.getElementById('composerModelLabel');
    if (!dot || !label) return;

    const models = state.runtimeSettings?.models || [];
    if (models.length === 0) {
        dot.classList.remove('ready');
        label.textContent = '请先导入 API 或 ACP 模型';
        renderComposerModelPopoverBody();
        return;
    }

    const byId = new Map(models.map(m => [m.id, m]));
    dot.classList.add('ready');

    if (state.chatExecStyle === 'SINGLE') {
        const chosen = byId.get(state.chatSingleModelId) || models[0];
        const isAcp = String(chosen.baseUrl || '').startsWith('acp://');
        label.textContent = isAcp ? `${chosen.modelId} (ACP)` : `${chosen.modelId}`;
    } else {
        const mainM = byId.get(state.chatMainModelId) || models[0];
        const subCount = (state.chatSubModelIds || []).filter(id => byId.has(id)).length || 1;
        label.textContent = `主: ${mainM.modelId} · 子代理 ${subCount}`;
    }

    const pop = document.getElementById('composerModelPopover');
    if (pop && !pop.classList.contains('hidden')) {
        renderComposerModelPopoverBody();
    }
}

function renderComposerModelPopoverBody() {
    const body = document.getElementById('composerModelPopoverBody');
    if (!body) return;

    const models = state.runtimeSettings?.models || [];
    if (models.length === 0) {
        body.innerHTML = `<div class="mp-empty">当前账号尚未导入任何 API 或本地 ACP 模型。<br/>点击下方按钮即可一键添加。</div>`;
        return;
    }

    const renderBadge = (m) => {
        const isAcp = String(m.baseUrl || '').startsWith('acp://');
        return isAcp
            ? `<span class="mp-opt-badge acp">ACP</span>`
            : `<span class="mp-opt-badge">${escapeHtml(m.providerName)}</span>`;
    };

    if (state.chatExecStyle === 'SINGLE') {
        body.innerHTML = `
          <div class="mp-sec-title">
            <span>选择单一回答模型（直连 1 轮响应）</span>
          </div>
          ${models.map(m => {
              const sel = m.id === state.chatSingleModelId;
              return `
                <div class="mp-option ${sel ? 'selected' : ''}" onclick="selectComposerSingleModel(${m.id})">
                  <div class="mp-opt-left">
                    <span class="mp-opt-name">${escapeHtml(m.modelId)}</span>
                    ${renderBadge(m)}
                  </div>
                  <span class="mp-check radio">${sel ? '✓' : ''}</span>
                </div>`;
          }).join('')}
        `;
        return;
    }

    const subSet = new Set(state.chatSubModelIds || []);
    body.innerHTML = `
      <div class="mp-sec-title">
        <span>主 Agent（规划决策与答案汇总 · 单选）</span>
      </div>
      ${models.map(m => {
          const sel = m.id === state.chatMainModelId;
          return `
            <div class="mp-option ${sel ? 'selected' : ''}" onclick="selectComposerMainModel(${m.id})">
              <div class="mp-opt-left">
                <span class="mp-opt-name">${escapeHtml(m.modelId)}</span>
                ${renderBadge(m)}
              </div>
              <span class="mp-check radio">${sel ? '✓' : ''}</span>
            </div>`;
      }).join('')}
      <div class="mp-sec-divider"></div>
      <div class="mp-sec-title">
        <span>子 Agent 池（工具执行与异构容错 · 多选）</span>
        <span>已选 ${subSet.size}</span>
      </div>
      ${models.map(m => {
          const sel = subSet.has(m.id);
          return `
            <div class="mp-option ${sel ? 'selected' : ''}" onclick="toggleComposerSubModel(${m.id})">
              <div class="mp-opt-left">
                <span class="mp-opt-name">${escapeHtml(m.modelId)}</span>
                ${renderBadge(m)}
              </div>
              <span class="mp-check">${sel ? '✓' : ''}</span>
            </div>`;
      }).join('')}
    `;
}

document.addEventListener('click', (e) => {
    const wrap = document.getElementById('composerModelWrap');
    if (wrap && !wrap.contains(e.target)) {
        closeComposerModelPopover();
    }
    const userWrap = document.getElementById('sidebarUserWrap');
    if (userWrap && !userWrap.contains(e.target)) {
        closeUserMenuPopover();
    }
});

function toggleUserMenuPopover(ev) {
    if (ev) ev.stopPropagation();
    document.getElementById('userMenuPopover')?.classList.toggle('hidden');
}

function closeUserMenuPopover() {
    document.getElementById('userMenuPopover')?.classList.add('hidden');
}

function openSettingsFromUserMenu() {
    closeUserMenuPopover();
    openSettingsModal();
}

/* ==================== 发送消息 + DeepSeek 动态思考链 + 逐字流式输出 ==================== */

async function handleSend() {
    if (state.isWaitingReply) return;
    if (state.pendingAttachments.some(a => a.uploading)) {
        alert('请等待附件上传完成');
        return;
    }

    const input = document.getElementById('promptInput');
    const text = input.value.trim();
    if (!text) return;

    const models = state.runtimeSettings?.models || [];
    if (models.length === 0) {
        openSettingsModal();
        return;
    }

    closeComposerModelPopover();

    const execStyle = state.chatExecStyle;
    const chosenMainId = execStyle === 'SINGLE' ? state.chatSingleModelId : state.chatMainModelId;
    const chosenSubIds = execStyle === 'SINGLE' ? [] : state.chatSubModelIds;
    const chosenMainObj = models.find(m => m.id === chosenMainId) || models[0];

    const attachmentsToUse = state.pendingAttachments.filter(a => a.attachmentId);
    const attachmentIds = attachmentsToUse.map(a => a.attachmentId);
    const attachmentNames = attachmentsToUse.map(a => a.fileName);

    input.value = '';
    state.pendingAttachments = [];
    renderAttachmentTray();

    document.getElementById('sendBtn').disabled = true;
    state.isWaitingReply = true;

    try {
        // 1. 如在空状态，静默创建新会话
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

        // 2. 立即在对话流渲染用户消息 + 动态滚动的 DeepSeek 思考链卡片（零延迟响应感！）
        const chatSec = document.getElementById('chatSection');
        chatSec.classList.remove('is-empty');

        const stream = document.getElementById('messageStream');
        bindStreamScrollSync();
        let inner = document.getElementById('messageInner');
        if (!inner) {
            inner = document.createElement('div');
            inner.className = 'message-inner';
            inner.id = 'messageInner';
            stream.innerHTML = '';
            stream.appendChild(inner);
        }

        const displayRaw = attachmentNames.length
            ? `${text}\n\n${attachmentNames.map(n => `[附件: ${n}]`).join(' ')}`
            : text;
        const userDom = createUserMessageDom(displayRaw);
        inner.appendChild(userDom);

        const newTurn = {
            turnIndex: state.turns.length + 1,
            question: displayRaw,
            answerSnippet: '',
            attachmentCount: attachmentNames.length,
            createdAt: new Date().toISOString(),
            taskId: null,
            domEl: userDom
        };
        state.turns.push(newTurn);
        state.activeTurnIndex = newTurn.turnIndex;
        renderTurnJumpRail();

        const liveTurnDom = createLiveAssistantTurnDom(execStyle, chosenMainObj?.modelId || '模型');
        inner.appendChild(liveTurnDom.row);
        scrollToBottomIfNear();

        // 3. 提交后端任务（携带本轮用户在底部选定的 SINGLE / ORCHESTRA 模式及主子模型 ID）
        const mRes = await fetch(`/api/v1/sessions/${state.currentSessionId}/messages`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
            body: JSON.stringify({
                message: text,
                attachmentIds,
                executionStyle: execStyle,
                mainEndpointId: chosenMainId,
                subEndpointIds: chosenSubIds
            })
        });

        if (!mRes.ok) {
            const err = await mRes.json().catch(() => ({}));
            finishLiveHarnessWithError(liveTurnDom, err.message || '请求提交失败');
            return;
        }

        const data = await mRes.json();
        newTurn.taskId = data.taskId;

        // 4. 订阅实时 SSE：一边动态滚动更新思考过程（折叠与展开均实时翻滚），一边在终态开启逐字流式吐字！
        streamLiveTurn(data.taskId, liveTurnDom, newTurn);

    } catch (e) {
        state.isWaitingReply = false;
        document.getElementById('sendBtn').disabled = false;
    }
}

function createLiveAssistantTurnDom(execStyle = 'ORCHESTRA', modelLabel = '模型') {
    const row = document.createElement('div');
    row.className = 'msg-row assistant';

    const initHeadline = execStyle === 'SINGLE'
        ? `正在请求 ${modelLabel} 思考…`
        : `正在解析问题并规划执行步骤…`;
    const initStep = execStyle === 'SINGLE'
        ? `模型连接就绪 · ${escapeHtml(modelLabel)}`
        : `编排引擎就绪 · 主代理 ${escapeHtml(modelLabel)}`;

    const harness = document.createElement('div');
    harness.className = 'ds-harness is-running';
    harness.dataset.execStyle = execStyle;
    harness.innerHTML = `
      <button type="button" class="ds-harness-toggle" title="点击切换完整展开或紧凑滚动折叠视图">
        <span class="ds-chevron">${HARNESS_CHEVRON_SVG}</span>
        <span class="ds-summary-viewport" data-role="ticker">
          <span class="ds-summary-line">${escapeHtml(initHeadline)}</span>
        </span>
      </button>
      <div class="ds-steps-viewport" data-role="steps-viewport">
        <div class="ds-steps-list" data-role="steps-list">
          <div class="ds-step-row" data-role="boot-step">
            <div class="ds-step-main">
              <span class="ds-step-icon">⚛</span>
              <span class="ds-step-label">初始化</span>
              <span class="ds-step-dot">·</span>
              <span class="ds-step-target">${initStep}</span>
            </div>
          </div>
        </div>
      </div>
      <div class="ds-running-footer">
        <span class="ds-pulse-glyph">✦</span>
        <span data-role="footer-timer">深度思考中，用时 0 秒 ...</span>
      </div>
    `;

    const viewport = harness.querySelector('[data-role="steps-viewport"]');
    harness.querySelector('.ds-harness-toggle').onclick = () => {
        harness.classList.toggle('is-folded');
        autoScrollStepsViewport(viewport);
    };

    const bubble = document.createElement('div');
    bubble.className = 'bubble md-body';

    row.appendChild(harness);
    row.appendChild(bubble);

    const startTime = performance.now();
    const footerTimerEl = harness.querySelector('[data-role="footer-timer"]');
    if (state.elapsedTimer) clearInterval(state.elapsedTimer);
    state.elapsedTimer = setInterval(() => {
        const sec = Math.max(0, Math.floor((performance.now() - startTime) / 1000));
        if (footerTimerEl) {
            footerTimerEl.textContent = `深度思考中，用时 ${sec} 秒 ...`;
        }
    }, 300);

    return { row, harness, bubble, startTime };
}

function rollHarnessHeadline(harness, newHeadline) {
    if (!newHeadline) return;
    const ticker = harness.querySelector('[data-role="ticker"]');
    if (!ticker) return;
    const current = ticker.textContent || '';
    if (current === newHeadline) return;
    const span = document.createElement('span');
    span.className = 'ds-summary-line';
    span.textContent = newHeadline;
    ticker.innerHTML = '';
    ticker.appendChild(span);
}

function streamLiveTurn(taskId, liveDom, turnObj) {
    if (state.chatEs) state.chatEs.close();

    const tracker = { pendingToolRows: new Map(), completedActions: new Set(), activeThoughtRow: null };
    const seen = new Set();
    let stepCounter = 0;

    const es = new EventSource(`/api/v1/tasks/${taskId}/events?after=0`);
    state.chatEs = es;

    es.onmessage = (e) => {
        const ev = JSON.parse(e.data);
        const key = `${ev.taskId}:${ev.eventNo}`;
        if (seen.has(key)) return;
        seen.add(key);

        stepCounter++;
        const isTerminal = ['completed', 'abstained', 'failed', 'cancelled'].includes(ev.kind);

        appendOrUpdateHarnessStep(liveDom.harness, ev, tracker);

        if (!isTerminal) {
            const nextHead = buildRunningHeadline(ev, tracker);
            if (nextHead) rollHarnessHeadline(liveDom.harness, nextHead);
        }

        scrollToBottomIfNear();

        if (isTerminal) {
            es.close();
            state.chatEs = null;
            if (state.elapsedTimer) { clearInterval(state.elapsedTimer); state.elapsedTimer = null; }

            const totalSec = Math.max(0.1, (performance.now() - liveDom.startTime) / 1000).toFixed(1);
            finalizeHarnessHeader(liveDom.harness, totalSec, ev.kind);

            const finalAnswer = ev.kind === 'completed'
                ? (ev.answer || '')
                : `本轮任务未生成完整回答（原因：${ev.reason || ev.kind}）`;

            if (turnObj) {
                turnObj.answerSnippet = stripMarkdownForPreview(finalAnswer).slice(0, 140);
            }

            // 开启丝滑逐字流式吐字 + 实时 Markdown 渲染，吐字结束后展示底部操作栏（复制/赞/踩/分享/时间）！
            streamMarkdownAnswer(liveDom.bubble, finalAnswer, async () => {
                liveDom.row.appendChild(createTurnFooterActionsDom(
                    taskId,
                    finalAnswer,
                    turnObj ? turnObj.question : '',
                    new Date().toISOString()
                ));
                scrollToBottomIfNear();
                state.isWaitingReply = false;
                document.getElementById('sendBtn').disabled = false;
                await loadSessions();
            });
        }
    };

    es.onerror = () => {
        if (state.elapsedTimer) { clearInterval(state.elapsedTimer); state.elapsedTimer = null; }
        state.isWaitingReply = false;
        document.getElementById('sendBtn').disabled = false;
    };
}

function finalizeHarnessHeader(harness, totalSec, terminalKind) {
    harness.classList.remove('is-running');
    harness.classList.add('is-done', 'is-folded');

    // 思考结束后展开最后一段思考的正文，以便用户点击展开时直接看到完整推理段落
    const thoughts = harness.querySelectorAll('.ds-step-row.is-thought');
    if (thoughts.length > 0) {
        thoughts[thoughts.length - 1].classList.remove('thought-collapsed');
        thoughts[thoughts.length - 1].querySelector('[data-role="thought-preview"]')?.classList.add('hidden');
    }

    const summary = terminalKind === 'completed'
        ? `已深度思考（用时 ${totalSec} 秒）`
        : `思考已中止（用时 ${totalSec} 秒）`;
    rollHarnessHeadline(harness, summary);
}

function finishLiveHarnessWithError(liveDom, errMsg) {
    if (state.elapsedTimer) { clearInterval(state.elapsedTimer); state.elapsedTimer = null; }
    finalizeHarnessHeader(liveDom.harness, '0.1', 'failed');
    liveDom.bubble.innerHTML = renderMarkdown(`**请求未能执行**：${errMsg}`);
    state.isWaitingReply = false;
    document.getElementById('sendBtn').disabled = false;
}

/**
 * 丝滑逐字流式吐字引擎：自适应长短文本步幅 + 标点自然停顿 + 实时 Markdown 渲染
 */
function streamMarkdownAnswer(bubbleEl, fullText, onComplete) {
    if (!fullText) {
        bubbleEl.innerHTML = '';
        if (onComplete) onComplete();
        return;
    }

    const totalLen = fullText.length;
    // 自适应步幅：短句逐字蹦出，长篇回答自动提速到约 1.8~2.4 秒内丝滑流完，绝不拖泥带水
    const baseChunk = Math.max(1, Math.ceil(totalLen / 110));
    let pos = 0;

    const tick = () => {
        pos = Math.min(totalLen, pos + baseChunk);
        const slice = fullText.slice(0, pos);
        bubbleEl.innerHTML = renderMarkdown(slice) + (pos < totalLen ? '<span class="stream-cursor"></span>' : '');
        scrollToBottomIfNear();

        if (pos < totalLen) {
            const lastChar = fullText[pos - 1];
            const isPunct = '，。！？；：\n,.!?:'.includes(lastChar);
            const delay = isPunct ? 34 : 18;
            state.streamTimer = setTimeout(tick, delay);
        } else {
            state.streamTimer = null;
            if (onComplete) onComplete();
        }
    };

    tick();
}

function scrollToBottomIfNear() {
    const stream = document.getElementById('messageStream');
    if (!stream) return;
    const distanceToBottom = stream.scrollHeight - stream.scrollTop - stream.clientHeight;
    if (distanceToBottom < 160) {
        stream.scrollTop = stream.scrollHeight;
    }
}

/* ==================== 评测单题步骤卡片构建 ==================== */

function buildStepCard(ev, index) {
    const card = document.createElement('div');
    card.className = 'step-card';

    const labelMap = {
        context: '上下文注入',
        thinking: '模型思考',
        delegated: ev.tool === 'direct_completion' ? '单模型直答' : '子代理委派',
        tool_started: '发起工具调用',
        format_breaker: '格式异常换路',
        tool_finished: '工具执行返回',
        completed: '生成最终结论',
        abstained: '证据不足弃答',
        failed: '执行中止'
    };
    const tagText = labelMap[ev.kind] || ev.kind;
    const roundText = ev.round ? `第 ${ev.round} 轮` : `步骤 ${index}`;

    card.innerHTML = `
      <div class="step-head">
        <span class="step-tag ${ev.kind}">${tagText}</span>
        <span>${roundText}</span>
      </div>
      <div class="step-body">${describeEvent(ev)}</div>`;
    return card;
}

function describeEvent(ev) {
    if (ev.kind === 'context') {
        return `注入运行上下文：<code>${escapeHtml(ev.target || '')}</code>`;
    }
    if (ev.kind === 'thinking') {
        return `<strong>${escapeHtml(ev.model || 'Agent')}</strong> 思考：${escapeHtml(ev.thought || '')}`;
    }
    if (ev.kind === 'tool_started') {
        return `调用工具 <code>${escapeHtml(ev.tool || '-')}</code> · ${escapeHtml(ev.target || '')}`;
    }
    if (ev.kind === 'delegated' && ev.tool === 'direct_completion') {
        return `单一模型模式：直接请求模型 <strong>${escapeHtml(ev.model || '-')}</strong> 生成回答。`;
    }
    if (ev.kind === 'delegated') {
        return `主代理选择子模型 <strong>${escapeHtml(ev.model || '-')}</strong>（工具：<code>${escapeHtml(ev.tool || '-')}</code>）${ev.target ? '：' + escapeHtml(ev.target) : ''}`;
    }
    if (ev.kind === 'format_breaker') {
        return `子模型 <strong>${escapeHtml(ev.model || '-')}</strong> 连续 ${ev.failures ?? 2} 次输出无法通过结构校验，已触发熔断并切换备用模型。`;
    }
    if (ev.kind === 'tool_finished') {
        return `工具 <code>${escapeHtml(ev.tool || 'tool')}</code> 执行完成，返回观测结果：<strong>${escapeHtml(ev.output || '')}</strong>`;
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
        setTimeout(loadBenchmarkRun, 800);
        setTimeout(loadBenchmarkRun, 3000);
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
        FAILED: ['失败', ''],
        CANCELLED: ['已取消', '']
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
          </td>`;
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

/* ==================== 模型与工具动态配置中心 ==================== */

const PROVIDER_PRESETS = {
    agy: { provider: 'Antigravity ACP', url: 'acp://agy', model: 'gemini-2.5-pro', vision: true },
    codex: { provider: 'Codex ACP', url: 'acp://codex', model: 'gpt-5', vision: false },
    deepseek: { provider: 'DeepSeek', url: 'https://api.deepseek.com/v1', model: 'deepseek-chat', vision: false },
    qwen: { provider: '阿里云百炼', url: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen-plus', vision: false },
    siliconflow: { provider: 'SiliconFlow', url: 'https://api.siliconflow.cn/v1', model: 'Qwen/Qwen2.5-72B-Instruct', vision: false },
    glm: { provider: '智谱 GLM', url: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-plus', vision: false },
    openrouter: { provider: 'OpenRouter', url: 'https://openrouter.ai/api/v1', model: 'openai/gpt-4o-mini', vision: true },
    ollama: { provider: 'Local Ollama', url: 'http://127.0.0.1:11434/v1', model: 'qwen2.5:14b', vision: false },
    bupt: { provider: '北邮校内网关', url: 'https://myai.bupt.edu.cn/llm-gw/v1', model: 'deepseek-v4-flash', vision: false }
};

async function loadRuntimeSettings() {
    try {
        const res = await fetch('/api/v1/settings');
        if (!res.ok) return;
        const cfg = await res.json();
        applyRuntimeSettingsToUi(cfg);
    } catch (_) {}
}

function applyRuntimeSettingsToUi(cfg) {
    state.runtimeSettings = cfg;
    const badge = document.getElementById('sidebarCfgBadge');
    if (badge) {
        if (cfg.ready) {
            badge.textContent = `已就绪 (${cfg.models.length})`;
            badge.classList.add('ok');
        } else {
            badge.textContent = '待配置';
            badge.classList.remove('ok');
        }
    }

    const serperTag = document.getElementById('serperStatusTag');
    if (serperTag) {
        serperTag.textContent = cfg.hasSerperKey ? `Serper 已配置 (${cfg.maskedSerperKey})` : cfg.searchModeLabel;
    }
    const jinaTag = document.getElementById('jinaStatusTag');
    if (jinaTag) {
        jinaTag.textContent = cfg.hasJinaKey ? `Jina 已配置 (${cfg.maskedJinaKey})` : cfg.readerModeLabel;
    }
    const proxyInput = document.getElementById('tProxyInput');
    if (proxyInput) proxyInput.value = cfg.httpProxy || '';

    renderModelPoolList(cfg);
    syncComposerSelectionWithSettings(cfg);
}

function openSettingsModal() {
    document.getElementById('settingsModal').classList.remove('hidden');
    if (!document.getElementById('bulkJsonTextarea').value.trim()) {
        fillSampleImportJson();
    }
    loadRuntimeSettings();
}

function closeSettingsModal() {
    document.getElementById('settingsModal').classList.add('hidden');
}

function switchSettingsTab(tab) {
    ['models', 'tools', 'import'].forEach(t => {
        const cap = t.charAt(0).toUpperCase() + t.slice(1);
        document.getElementById('mTab' + cap).classList.toggle('active', t === tab);
        document.getElementById('sPane' + cap).classList.toggle('hidden', t !== tab);
    });
}

function applyProviderPreset(key) {
    const p = PROVIDER_PRESETS[key];
    if (!p) return;
    document.getElementById('mProviderInput').value = p.provider;
    document.getElementById('mBaseUrlInput').value = p.url;
    document.getElementById('mModelIdInput').value = p.model;
    document.getElementById('mVisionCheck').checked = p.vision;
    document.getElementById('mApiKeyInput').focus();
}

async function testDraftModel() {
    const fb = document.getElementById('draftTestFeedback');
    fb.className = 'test-feedback';
    fb.textContent = '正在探测连通性…';

    const payload = {
        baseUrl: document.getElementById('mBaseUrlInput').value.trim(),
        modelId: document.getElementById('mModelIdInput').value.trim(),
        apiKey: document.getElementById('mApiKeyInput').value.trim()
    };

    try {
        const res = await fetch('/api/v1/settings/models/test', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        const data = await res.json();
        if (res.ok && data.ok) {
            fb.className = 'test-feedback ok';
            fb.textContent = `✓ ${data.message}`;
        } else {
            fb.className = 'test-feedback err';
            fb.textContent = `✕ ${data.message || '连接失败'}`;
        }
    } catch (e) {
        fb.className = 'test-feedback err';
        fb.textContent = `✕ 请求异常: ${e.message}`;
    }
}

async function addModelEndpoint() {
    const fb = document.getElementById('draftTestFeedback');
    const payload = {
        providerName: document.getElementById('mProviderInput').value.trim(),
        modelId: document.getElementById('mModelIdInput').value.trim(),
        baseUrl: document.getElementById('mBaseUrlInput').value.trim(),
        apiKey: document.getElementById('mApiKeyInput').value.trim(),
        supportsVision: document.getElementById('mVisionCheck').checked
    };
    if (!payload.modelId || !payload.baseUrl) {
        fb.className = 'test-feedback err';
        fb.textContent = '请填写模型 ID 与 Base URL';
        return;
    }

    const res = await fetch('/api/v1/settings/models', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
    });
    const data = await res.json();
    if (!res.ok) {
        fb.className = 'test-feedback err';
        fb.textContent = data.message || '保存失败';
        return;
    }
    document.getElementById('mApiKeyInput').value = '';
    fb.className = 'test-feedback ok';
    fb.textContent = '✓ 已加密保存至模型池';
    applyRuntimeSettingsToUi(data);
}

function renderModelPoolList(cfg) {
    const box = document.getElementById('modelPoolList');
    if (!box) return;
    if (!cfg.models || cfg.models.length === 0) {
        box.innerHTML = '<div class="empty-trace" style="padding:20px 0">尚未导入模型，请点击上方预设模板添加或使用 JSON 批量导入</div>';
        return;
    }

    const subSet = new Set(cfg.subEndpointIds || []);
    box.innerHTML = '';
    cfg.models.forEach(m => {
        const isMain = cfg.mainEndpointId === m.id;
        const isSub = subSet.has(m.id);
        const isVis = cfg.visionEndpointId === m.id;

        const row = document.createElement('div');
        row.className = 'model-row';
        row.innerHTML = `
          <div class="model-info">
            <div class="model-title">
              <span>${escapeHtml(m.modelId)}</span>
              <span class="provider-pill">${escapeHtml(m.providerName)}</span>
              ${m.supportsVision ? '<span class="provider-pill" style="background:#eef2ff;color:#4338ca">Vision</span>' : ''}
            </div>
            <div class="model-meta">${escapeHtml(m.baseUrl)} · Key: ${escapeHtml(m.maskedKey || 'EMPTY')}</div>
          </div>
          <div class="role-controls">
            <label class="role-toggle ${isMain ? 'checked' : ''}" onclick="setMainRole(${m.id})">
              <input type="radio" name="mainRole" ${isMain ? 'checked' : ''} style="display:none" />
              <span>主代理</span>
            </label>
            <label class="role-toggle ${isSub ? 'checked' : ''}" onclick="toggleSubRole(${m.id})">
              <input type="checkbox" ${isSub ? 'checked' : ''} style="display:none" />
              <span>子代理池</span>
            </label>
            <label class="role-toggle ${isVis ? 'checked' : ''}" onclick="toggleVisionRole(${m.id})">
              <input type="checkbox" ${isVis ? 'checked' : ''} style="display:none" />
              <span>视觉</span>
            </label>
            <button class="ghost-btn" style="height:28px;padding:0 10px;font-size:12px" onclick="pingSavedModel(${m.id}, this)">测速</button>
            <button class="ghost-btn" style="height:28px;padding:0 10px;font-size:12px;color:#dc2626" onclick="removeSavedModel(${m.id})">删除</button>
          </div>`;
        box.appendChild(row);
    });
}

async function setMainRole(id) {
    const cfg = state.runtimeSettings;
    if (!cfg) return;
    await pushProfileUpdate({
        mainEndpointId: id,
        subEndpointIds: cfg.subEndpointIds,
        visionEndpointId: cfg.visionEndpointId
    });
}

async function toggleSubRole(id) {
    const cfg = state.runtimeSettings;
    if (!cfg) return;
    const set = new Set(cfg.subEndpointIds || []);
    if (set.has(id)) set.delete(id); else set.add(id);
    await pushProfileUpdate({
        mainEndpointId: cfg.mainEndpointId,
        subEndpointIds: Array.from(set),
        visionEndpointId: cfg.visionEndpointId
    });
}

async function toggleVisionRole(id) {
    const cfg = state.runtimeSettings;
    if (!cfg) return;
    const nextVis = cfg.visionEndpointId === id ? null : id;
    await pushProfileUpdate({
        mainEndpointId: cfg.mainEndpointId,
        subEndpointIds: cfg.subEndpointIds,
        visionEndpointId: nextVis
    });
}

async function pushProfileUpdate(partial) {
    const res = await fetch('/api/v1/settings/profile', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(partial)
    });
    if (res.ok) applyRuntimeSettingsToUi(await res.json());
}

async function pingSavedModel(id, btn) {
    const orig = btn.textContent;
    btn.textContent = '…';
    const res = await fetch('/api/v1/settings/models/test', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ endpointId: id })
    });
    const data = await res.json();
    btn.textContent = data.ok ? `${data.latencyMs}ms` : '失败';
    setTimeout(() => { btn.textContent = orig; }, 2500);
}

async function removeSavedModel(id) {
    const res = await fetch(`/api/v1/settings/models/${id}`, { method: 'DELETE' });
    if (res.ok) applyRuntimeSettingsToUi(await res.json());
}

async function saveToolSettings() {
    const fb = document.getElementById('toolSaveFeedback');
    const payload = {
        mainEndpointId: state.runtimeSettings?.mainEndpointId,
        subEndpointIds: state.runtimeSettings?.subEndpointIds,
        visionEndpointId: state.runtimeSettings?.visionEndpointId,
        serperApiKey: document.getElementById('tSerperInput').value.trim() || null,
        jinaApiKey: document.getElementById('tJinaInput').value.trim() || null,
        httpProxy: document.getElementById('tProxyInput').value.trim()
    };
    const res = await fetch('/api/v1/settings/profile', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
    });
    const data = await res.json();
    if (!res.ok) {
        fb.className = 'test-feedback err';
        fb.textContent = data.message || '保存失败';
        return;
    }
    document.getElementById('tSerperInput').value = '';
    document.getElementById('tJinaInput').value = '';
    fb.className = 'test-feedback ok';
    fb.textContent = '✓ 工具与代理配置已保存';
    applyRuntimeSettingsToUi(data);
}

async function clearToolKey(which) {
    const payload = {
        mainEndpointId: state.runtimeSettings?.mainEndpointId,
        subEndpointIds: state.runtimeSettings?.subEndpointIds,
        visionEndpointId: state.runtimeSettings?.visionEndpointId,
        clearSerperKey: which === 'serper',
        clearJinaKey: which === 'jina'
    };
    await pushProfileUpdate(payload);
}

function fillSampleImportJson() {
    const sample = {
        models: [
            {
                providerName: "Antigravity ACP",
                modelId: "gemini-2.5-pro",
                baseUrl: "acp://agy",
                apiKey: "",
                supportsVision: true,
                assignRole: "main"
            },
            {
                providerName: "DeepSeek",
                modelId: "deepseek-chat",
                baseUrl: "https://api.deepseek.com/v1",
                apiKey: "sk-replace-with-your-deepseek-key",
                supportsVision: false,
                assignRole: "sub"
            },
            {
                providerName: "阿里云百炼",
                modelId: "qwen-plus",
                baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1",
                apiKey: "sk-replace-with-your-dashscope-key",
                supportsVision: false,
                assignRole: "sub"
            }
        ],
        serperApiKey: "",
        jinaApiKey: "",
        httpProxy: ""
    };
    document.getElementById('bulkJsonTextarea').value = JSON.stringify(sample, null, 2);
}

async function runBulkImport() {
    const fb = document.getElementById('importFeedback');
    let parsed;
    try {
        parsed = JSON.parse(document.getElementById('bulkJsonTextarea').value);
    } catch (e) {
        fb.className = 'test-feedback err';
        fb.textContent = 'JSON 语法错误，请检查格式';
        return;
    }
    const res = await fetch('/api/v1/settings/import', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(parsed)
    });
    const data = await res.json();
    if (!res.ok) {
        fb.className = 'test-feedback err';
        fb.textContent = data.message || '导入失败';
        return;
    }
    fb.className = 'test-feedback ok';
    fb.textContent = '✓ 批量导入成功！';
    applyRuntimeSettingsToUi(data);
    setTimeout(() => switchSettingsTab('models'), 700);
}

// 启动初始化：先校验 HttpOnly 会话登录态，未登录展示安全认证门禁
async function bootstrapApp() {
    try {
        const res = await fetch('/api/v1/auth/me');
        if (!res.ok) {
            showAuthOverlay('login');
            return;
        }
        const user = await res.json();
        onAuthenticated(user);
    } catch (_) {
        showAuthOverlay('login');
    }
}

function showAuthOverlay(mode = 'login') {
    state.authMode = mode;
    updateAuthFormUi();
    document.getElementById('authOverlay').classList.remove('hidden');
    document.getElementById('authUsername').focus();
}

function toggleAuthMode() {
    state.authMode = state.authMode === 'login' ? 'register' : 'login';
    document.getElementById('authErrorBox').classList.add('hidden');
    updateAuthFormUi();
}

function updateAuthFormUi() {
    const isReg = state.authMode === 'register';
    document.getElementById('authTitle').textContent = isReg ? '创建账号' : '欢迎回来';
    document.getElementById('authSubtitle').textContent = isReg
        ? '填写以下信息以完成注册'
        : '登录你的账号以继续对话';
    document.getElementById('authDisplayField').classList.toggle('hidden', !isReg);
    document.getElementById('authSubmitBtn').textContent = isReg ? '注册' : '登录';
    document.getElementById('authSwitchHint').textContent = isReg ? '已有账号？' : '还没有账号？';
    document.getElementById('authSwitchBtn').textContent = isReg ? '直接登录' : '注册新账号';
}

async function submitAuthForm() {
    const errBox = document.getElementById('authErrorBox');
    errBox.classList.add('hidden');

    const username = document.getElementById('authUsername').value.trim();
    const displayName = document.getElementById('authDisplayName').value.trim();
    const password = document.getElementById('authPassword').value;

    if (!username || !password) {
        errBox.textContent = '请输入用户名与密码';
        errBox.classList.remove('hidden');
        return;
    }

    const btn = document.getElementById('authSubmitBtn');
    btn.disabled = true;

    const url = state.authMode === 'register' ? '/api/v1/auth/register' : '/api/v1/auth/login';
    const body = state.authMode === 'register'
        ? { username, displayName, password }
        : { username, password };

    try {
        const res = await fetch(url, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        const data = await res.json().catch(() => ({}));
        if (!res.ok) {
            errBox.textContent = data.message || '认证失败，请检查输入';
            errBox.classList.remove('hidden');
            btn.disabled = false;
            return;
        }
        document.getElementById('authPassword').value = '';
        btn.disabled = false;
        onAuthenticated(data);
    } catch (e) {
        errBox.textContent = '网络请求异常: ' + e.message;
        errBox.classList.remove('hidden');
        btn.disabled = false;
    }
}

function onAuthenticated(user) {
    state.currentUser = user;
    document.getElementById('authOverlay').classList.add('hidden');
    closeUserMenuPopover();

    const disp = user.displayName || user.username || 'User';
    const handle = '@' + user.username;
    document.getElementById('userDisplayName').textContent = disp;
    document.getElementById('userHandle').textContent = handle;
    document.getElementById('userAvatar').textContent = disp.slice(0, 2).toUpperCase();

    const umName = document.getElementById('umHeaderName');
    const umHandle = document.getElementById('umHeaderHandle');
    if (umName) umName.textContent = disp;
    if (umHandle) umHandle.textContent = handle;

    startNewChat();
    loadSessions();
    loadRuntimeSettings();
}

async function handleLogout() {
    closeUserMenuPopover();
    stopActiveTimers();
    await fetch('/api/v1/auth/logout', { method: 'POST' }).catch(() => {});
    state.currentUser = null;
    state.sessions = [];
    state.turns = [];
    state.currentSessionId = null;
    document.getElementById('sessionList').innerHTML = '';
    document.getElementById('messageStream').innerHTML = '';
    renderTurnJumpRail();
    showAuthOverlay('login');
}

bootstrapApp();
