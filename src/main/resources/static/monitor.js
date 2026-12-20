"use strict";

const el = id => document.getElementById(id);
const fmt = value => value == null ? '—' : value.toLocaleString('zh-CN');
const ms = n => n == null ? '—' : n < 1000 ? n + ' ms' : (n / 1000).toFixed(2) + ' s';
const clock = n => new Date(n).toLocaleTimeString('zh-CN', {hour12:false});
const date = n => new Date(n).toLocaleDateString('zh-CN', {month:'2-digit',day:'2-digit'});
const tokenTotal = row => row.usage_count ? fmt(row.input_tokens + row.output_tokens) : row.model_calls ? '—' : '0';
function element(tag, cls, value) {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    if (value != null) n.textContent = value;
    return n;
}
async function get(path) {
    const res = await fetch('/api/diagnostics/' + path, {cache:'no-store'});
    if (!res.ok) throw new Error(res.status === 404 ? '未找到记录，可能已过期或被删除。' : '读取诊断失败，请刷新重试（HTTP ' + res.status + '）。');
    return res.json();
}

const states = {
    SUCCEEDED:'已完成', SUCCESS:'成功', COMPLETED:'完成', FAILED:'失败', INTERRUPTED:'中断', DEGRADED:'降级',
    SKIPPED:'跳过', CANCELLED:'取消', REJECTED:'拒绝', DENIED:'未授权', UNAVAILABLE:'不可用', TIMEOUT:'超时',
    FOUND:'命中', EMPTY:'无结果', LIMIT:'超限', INVALID:'无效', NEED_INPUT:'待补充', NOT_FOUND:'未找到'
};
const answers = {NOT_FOUND:'未查到记录', NORMAL:'正常回答', FALLBACK:'知识兜底', PARTIAL:'部分完成', NEED_INPUT:'需要补充', UNKNOWN:'结果待核实', NO_ANSWER:'无回答'};
function badge(status) {
    const tone = ['SUCCEEDED','SUCCESS','COMPLETED','FOUND'].includes(status) ? 'ok'
        : ['FAILED','REJECTED','DENIED','UNAVAILABLE','TIMEOUT'].includes(status) ? 'bad'
        : ['SKIPPED','CANCELLED'].includes(status) ? '' : 'warn';
    return element('span','badge ' + tone,states[status] || status);
}
function outcome(r) {
    return r.execution_status === 'SUCCEEDED' && r.degraded ? 'DEGRADED' : r.execution_status;
}

function metric(label, value, description, color, path) {
    const box = element('div','metric panel');
    const icon = document.createElementNS('http://www.w3.org/2000/svg','svg');
    const line = document.createElementNS(icon.namespaceURI, 'path');
    line.setAttribute('d',path);
    icon.append(line);
    icon.setAttribute('viewBox','0 0 24 24');
    icon.setAttribute('aria-hidden','true');
    box.style.setProperty('--tone',color);
    box.style.setProperty('--tint',color+'12');
    box.append(icon,element('div','caption',label),element('strong','',value),element('p','',description));
    return box;
}
function overview(data) {
    const s = data.summary;
    const rate = s.total ? (100 * s.succeeded / s.total).toFixed(1) + '%' : '—';
    el('metrics').replaceChildren(
        metric('执行次数',fmt(s.total),`失败 ${s.failed} · 中断 ${s.interrupted}`,'#315fe7','M4 20V12M10 20V4M16 20V9M22 20V14'),
        metric('完成率',rate,`完成 ${s.succeeded} · 其中降级 ${s.degraded}`,'#079271','M21 12a9 9 0 1 1-9-9 9 9 0 0 1 9 9m-13 0 3 3 5-6'),
        metric('P95 耗时',ms(s.p95_ms),'平均首段正文 ' + ms(s.avg_first_ms),'#b56c0d','M21 12a9 9 0 1 1-9-9 9 9 0 0 1 9 9M12 7v5l4 2'),
        metric('Token 用量',tokenTotal(s),`用量上报 ${s.usage_count || 0} / ${s.model_calls || 0} 次调用`,'#7952cc','M3 7l9-5 9 5-9 5-9-5m0 5 9 5 9-5M3 17l9 5 9-5')
    );
    renderTrend(data);
    el('series').onchange = () => renderTrend(data);
    const at = i => data.startMs + data.bucketMs*i;
    renderComponents(s);
    const agent = el('agent').value;
    el('agent').replaceChildren(new Option('全部 Agent',''), ...data.agents.map(a => new Option(a,a)));
    if (agent && !data.agents.includes(agent)) el('agent').add(new Option(agent,agent));
    el('agent').value = agent;
    el('updated').textContent = '更新于 ' + clock(at(24));
}

function renderTrend(data) {
    const series = el('series').value;
    const parts = {
        executions:[['succeeded','完成','#557ff5'],['failed','失败','#ef7182'],['interrupted','中断','#f1ae44']],
        duration:[['avg_total_ms','整轮均值 (ms)','#557ff5']],
        tokens:[['input_tokens','输入','#9867db'],['output_tokens','输出','#13ab91']]
    }[series];
    const total = r => parts.reduce((sum,[key]) => sum+(r[key] || 0),0);
    const max = Math.max(1,...data.trend.map(total));
    el('legend').replaceChildren(...parts.map(([,name,color]) => {
        const label = element('span','',name);
        label.style.setProperty('--color',color);
        return label;
    }));
    const at = i => data.startMs + data.bucketMs*i;
    const tick = i => data.bucketMs >= 3600000 ? date(at(i)) + ' ' + clock(at(i)).slice(0,5) : clock(at(i)).slice(0,5);
    el('trend').replaceChildren();
    for (let i=0; i<24; i++) {
        const r = data.trend.find(item => item.bucket === i) || {succeeded:0,failed:0,interrupted:0,total:0};
        const bar = element('div','column');
        const info = parts.map(([key,name]) => name+' '+fmt(r[key])).join(' · ');
        const text = tick(i)+' – '+tick(i+1)+'\n'+info;
        bar.setAttribute('aria-label',text);
        if (r.total) bar.tabIndex = 0;
        bar.append(element('span','tip',text));
        for (const [key,,color] of parts) {
            if (!r[key]) continue;
            const piece = element('i');
            piece.style.background = color;
            piece.style.height = (r[key]/max*81)+'%';
            bar.append(piece);
        }
        if (total(r) && total(r)<1000) bar.append(element('b','',total(r)));
        el('trend').append(bar);
    }
    el('axis').replaceChildren(...(data.bucketMs >= 3600000 ? [0,12,24] : [0,6,12,18,24]).map(i => element('span','',tick(i))));
}
function renderComponents(s) {
    const components = [['模型',s.model_calls,'#557ff5'],['Agent 委派',s.delegations,'#966ee6'],
        ['RAG 检索',s.rag_calls,'#16ac92'],['MCP 工具',s.mcp_calls,'#eaab42']];
    const most = Math.max(1,...components.map(c => c[1]));
    el('components').replaceChildren(...components.map(([name,number,color]) => {
        const row = element('div','component');
        const track = element('div','track');
        const bar = element('i');
        bar.style.width = 100*number/most+'%';
        bar.style.background = color;
        track.append(bar);
        row.append(element('span','',name), track, element('b','',fmt(number || 0)));
        return row;
    }));
}

const fields = {
    reason:'原因', mode:'策略', policyOnly:'纯政策问题', toolEnabled:'开放知识工具', source:'来源', taskId:'子任务 ID',
    existing:'已有请求', attempt:'尝试次数', newSession:'新会话', messages:'消息数', redisHit:'Redis 命中', dirty:'待重建',
    agent:'所属 Agent', reasoningTokens:'推理 Token', model:'模型', inputTokens:'输入 Token', cachedTokens:'缓存 Token', outputTokens:'输出 Token', firstTextMs:'首段正文 (ms)',
    timeoutMs:'超时阈值 (ms)', before:'处理前', after:'处理后', historyRemoved:'裁剪历史', removed:'已移除', maxInput:'输入上限',
    remainingBefore:'扣减前余额', remainingAfter:'扣减后余额', estimatedTokens:'预估 Token', sourceTokens:'摘要源 Token',
    memoryEnabled:'长期记忆开启', memoryCandidates:'候选记忆', memoryInjected:'注入记忆', candidates:'候选数量',
    profile:'偏好数', pending:'待处理数', distill:'安排蒸馏', keywordFallback:'关键词兜底', hits:'命中数',
    topK:'Top K', hybrid:'混合检索', rerank:'重排', decision:'知识平台决策', httpStatus:'HTTP 状态', answerable:'允许回答',
    returned:'返回候选', accepted:'可用候选', received:'收到候选', added:'新接纳', duplicates:'重复', invalid:'无效',
    document:'文档标识', score:'相关度', position:'位置', overBudget:'超出预算', overCount:'超出条数', maxTokens:'Token 上限',
    knowledgeCount:'知识片段数', knowledgeTokens:'知识 Token', guardOnly:'仅注入约束', reusedFrom:'复用节点',
    bm25Hits:'关键词命中', knnHits:'向量命中', rerankKept:'重排保留', cacheHit:'命中缓存', maxSearches:'检索上限',
    authMs:'服务端鉴权 (ms)', dbMs:'服务端数据库 (ms)', totalMs:'服务端耗时 (ms)',
    error:'异常类型', client:'客户端', verified:'已核验', usedBefore:'已用次数', activeBefore:'执行中', maxTasks:'任务上限', maxParallel:'并发上限'
};
const tabs = {
    '调用链': () => true,
    'Agent': n => ['AGENT','DELEGATION','TASK_BUDGET','TOOL_CHOICE'].includes(n.type),
    '模型': n => ['REASONING','MODEL','TOOL_CHOICE'].includes(n.type),
    'MCP': n => n.type.startsWith('MCP') || ['TOOL','VALIDATION'].includes(n.type),
    'RAG': n => n.type.startsWith('RAG'),
    '记忆': n => n.type.startsWith('MEMORY') || ['STATE_CONFIRM','SUMMARY','BUDGET'].includes(n.type),
    'Token': n => ['MODEL','BUDGET','TASK_BUDGET'].includes(n.type)
};
function nodeRow(n, parents, duration, flat) {
    const row = element('details');
    const line = element('summary','row');
    const title = element('div','node-title');
    const branch = [];
    for (let p=parents.get(n.parentId); p && p.id<n.id && branch.length<32; p=parents.get(p.parentId)) branch.unshift(p);
    title.style.setProperty('--depth',(flat ? 0 : branch.length*12)+'px');
    const prefix = {DELEGATION:'委派 · ',TOOL_CHOICE:'选择 · ',MCP:'远程 · ',TOOL:'工具 · '}[n.type] || '';
    const suffix = n.attributes.agent ? ' · '+n.attributes.agent : '';
    title.append(element('span','',prefix+n.name+suffix));
    const time = element('div','time');
    const bar = element('i');
    bar.style.marginLeft = Math.min(99,100*n.startMs/duration)+'%';
    bar.style.width = 100*n.elapsedMs/duration+'%';
    const state = badge(n.status);
    bar.style.background = state.classList.contains('bad') ? '#ea5369' : state.classList.contains('warn') ? '#eda22b'
        : n.status === 'SKIPPED' ? '#9daac0' : n.type.startsWith('RAG') ? '#13ab91'
        : ['MODEL','REASONING','BUDGET'].includes(n.type) ? '#9867db' : '#557ff5';
    time.append(bar);
    line.title = `#${n.id} ${n.name} · +${n.startMs} ms · ${n.elapsedMs} ms`;
    line.append(title,state,time,element('span','',ms(n.elapsedMs)));
    const cells = element('div','fields');
    const meta = {'名称':n.name,'节点':`#${n.id} · ${n.type}`,'开始偏移':n.startMs+' ms','耗时':n.elapsedMs+' ms'};
    if (branch.length) meta['上级'] = branch.map(p => '#'+p.id+' '+p.name).join(' › ');
    for (const [key,value] of Object.entries({...meta,...n.attributes})) {
        const text = typeof value === 'boolean' ? (value ? '是' : '否') : value;
        const pair = element('dl');
        pair.style.margin = 0;
        pair.append(element('dt','',fields[key] || key),element('dd','',text));
        cells.append(pair);
    }
    row.append(line,cells);
    return row;
}

function showNodes(r, key) {
    const nodes = r.detail.nodes;
    const parents = new Map(nodes.map(n => [n.id,n]));
    const selected = nodes.filter(tabs[key]);
    const stats = {
        '调用链': '横轴为整轮耗时，点击节点查看参数与结果。并行区间可能重叠。',
        'Agent': `委派 ${r.delegations} 次 · ${r.agents || '未进入 Agent'}`,
        '模型': `调用 ${r.model_calls} 次 · 合并重叠耗时 ${ms(r.model_wall_ms)} · 累计耗时 ${ms(r.model_cumulative_ms)}`,
        'RAG': `实际请求 ${r.rag_calls} 次 · 耗时 ${ms(r.retrieval_ms)} · 接纳 ${r.documents} 个片段`,
        'MCP': `远程调用 ${r.mcp_calls} 次 · 耗时 ${ms(r.mcp_ms)}`,
        '记忆': `长期记忆候选 ${r.memories} 条 · 展开输入预算可查看注入情况`,
        'Token': `输入 ${fmt(r.input_tokens)} · 输出 ${fmt(r.output_tokens)} · 缓存 ${fmt(r.cached_tokens)} · 用量上报 ${r.usage_count} / ${r.model_calls} 次`
    };
    for (const tab of document.querySelectorAll('.tabs button')) tab.setAttribute('aria-pressed',tab.textContent === key);
    const list = el('nodes');
    list.replaceChildren(element('p','note',stats[key]));
    if (!selected.length) return list.append(element('p','empty','本次执行没有该类节点'));
    const header = element('div','row head');
    const axis = element('div','ticks');
    const duration = Math.max(1,r.total_ms);
    for (const fraction of [0,.5,1]) axis.append(element('span','',ms(Math.round(r.total_ms*fraction))));
    header.append(element('span','','执行节点'),element('span','','状态'),axis,element('span','','耗时'));
    list.append(header,...selected.map(n => nodeRow(n,parents,duration,key !== '调用链')));
}

function renderDetail(r, attempts) {
    const head = element('div','detail-head');
    const top = element('div','toolbar');
    const title = element('div','detail-title');
    const question = element('h3','question',r.preview || '执行详情');
    question.title = question.textContent;
    title.append(badge(r.execution_status),question);
    top.append(title);
    const picker = element('select');
    picker.id = 'attempt';
    picker.setAttribute('aria-label','切换执行尝试');
    attempts.forEach(a => picker.add(new Option(`第 ${a.attempt_no} 次 · ${states[a.execution_status]}`,a.attempt_no)));
    picker.value = r.attempt_no;
    picker.disabled = attempts.length < 2;
    picker.onchange = () => {
        pinned = true;
        selectTurn(r.turn_id, Number(picker.value));
    };
    top.append(picker);
    const stamp = date(r.started_ms)+' '+clock(r.started_ms);
    const meta = element('details','metadata');
    meta.append(element('summary','',`${stamp}　·　轮次 ${r.turn_id.slice(0,8)}　·　${answers[r.answer_type]}`));
    for (const [key,value] of [['会话',r.session_id],['轮次',r.turn_id],['执行',r.execution_id]]) {
        meta.append(element('p','',key+' ID　'+value));
    }
    head.append(top,meta);
    if (r.completeness === 'RECOVERED') {
        head.append(element('p','notice warn','超时回收的轮次，仅记录终态，缺少原执行过程和耗时。'));
        return el('detail').replaceChildren(head);
    }
    const facts = element('div','facts');
    for (const [k,v] of [['总耗时',ms(r.total_ms)],['首段正文',ms(r.first_text_ms)],['模型',r.model_calls+' 次'],
        ['委派',r.delegations+' 次'],['RAG',r.rag_calls+' 次'],['MCP',r.mcp_calls+' 次'],['Token',tokenTotal(r)]]) {
        const fact = element('div','fact',k);
        fact.append(element('b','',v));
        facts.append(fact);
    }
    head.append(facts);
    const failure = r.detail.nodes.find(n => n.attributes.error);
    const rejected = r.detail.nodes.find(n => n.type === 'RAG_HTTP' && n.attributes.accepted === 0 && n.attributes.decision);
    if (r.error_code) {
        const info = failure ? ' · '+failure.name+' / '+failure.attributes.error : '';
        head.append(element('p','notice bad',r.error_code+info));
    } else if (rejected) {
        const a = rejected.attributes;
        head.append(element('p','notice warn',`知识平台返回 ${a.returned} 个候选，接纳 0 个。平台决策为 ${a.decision}。`));
    } else if (r.degraded) {
        const issue = r.detail.nodes.find(n => ['DEGRADED','FAILED','TIMEOUT','REJECTED','DENIED','UNAVAILABLE'].includes(n.status));
        head.append(element('p','notice warn','本次执行有降级'+(issue ? ' · '+issue.name+' / '+(issue.attributes.reason || issue.status) : '')));
    }
    if (r.completeness === 'PARTIAL') head.append(element('p','notice warn','部分节点或模型用量缺失，以下为已采集数据。'));
    const nav = element('nav','tabs');
    const list = element('div');
    list.id = 'nodes';
    for (const key of Object.keys(tabs)) {
        const tab = element('button','',key);
        tab.onclick = () => showNodes(r,key);
        nav.append(tab);
    }
    el('detail').replaceChildren(head,nav,list);
    showNodes(r,'调用链');
}

let selection = 0;
let selectedId = null;
let request = 0;
let rows = [];
let pinned = false;
function highlight() {
    for (const btn of el('records').children) {
        const active = btn.dataset.id === selectedId;
        btn.classList.toggle('selected',active);
        btn.setAttribute('aria-pressed',active);
    }
}
async function selectTurn(turn, attempt, scroll=false, retry=false) {
    const current = ++selection;
    el('detail').replaceChildren(element('p','empty','正在读取执行详情…'));
    try {
        let attempts, row;
        for (let i=0; i<(retry ? 5 : 1); i++) {
            if (i) await new Promise(resolve => setTimeout(resolve,i*300));
            if (current !== selection) return;
            attempts = await get('turns/'+encodeURIComponent(turn));
            row = attempt ? attempts.find(a => a.attempt_no === attempt) : attempts[0];
            if (row) break;
        }
        if (current !== selection) return;
        if (!row) throw new Error('尚无该次执行的诊断。记录可能正在保存、未开启采集或已过期。');
        const detail = await get('executions/'+row.execution_id);
        if (current !== selection) return;
        selectedId = row.execution_id;
        highlight();
        renderDetail(detail,attempts);
        history.replaceState(null,'','?'+new URLSearchParams({turn,attempt:row.attempt_no}));
    } catch (err) {
        if (current !== selection) return;
        selectedId = null;
        highlight();
        const again = element('button','','重新读取');
        again.onclick = () => selectTurn(turn,attempt,false,true);
        const msg = element('div','empty');
        msg.append(element('p','',err.message),again);
        el('detail').replaceChildren(msg);
    }
    if (scroll) el('detail').scrollIntoView({block:'start'});
}

function renderRecords() {
    const items = rows.map(r => {
        const item = element('button','record');
        item.dataset.id = r.execution_id;
        const meta = element('div','record-meta');
        meta.append(badge(outcome(r)),element('span','',date(r.started_ms)+' '+clock(r.started_ms)),element('span','',ms(r.total_ms)));
        const question = element('div','question',r.preview || '轮次 '+r.turn_id.slice(0,8));
        const route = element('div','record-meta');
        route.append(element('span','',`第 ${r.attempt_no} 次 · ${answers[r.answer_type]}`),element('span','',`${tokenTotal(r)} Token`));
        item.append(question,meta,route);
        item.onclick = () => {
            pinned = true;
            selectTurn(r.turn_id,r.attempt_no,window.innerWidth <= 830);
        };
        return item;
    });
    el('count').textContent = rows.length+' 条';
    el('records').replaceChildren(...items);
    if (!rows.length) el('records').append(element('p','empty','该范围内暂无匹配记录'));
    highlight();
}

async function refresh(mode='manual') {
    const current = ++request;
    const params = new URLSearchParams({hours:el('hours').value, status:el('status').value, agent:el('agent').value});
    const append = mode === 'more';
    if (append) params.set('before',rows.at(-1).id);
    el('error').hidden = true;
    el('refresh').disabled = el('more').disabled = true;
    try {
        const [page, data] = await Promise.all([get('recent?'+params),append ? null : get('overview?hours='+el('hours').value)]);
        if (current !== request) return;
        if (data) overview(data);
        rows = append ? rows.concat(page.items) : page.items;
        renderRecords();
        el('more').hidden = !page.more;
        if (append) return;
        if (mode === 'filter') pinned = false;
        const target = new URLSearchParams(location.search);
        if (mode === 'initial' && target.has('turn')) {
            pinned = true;
            await selectTurn(target.get('turn'),Number(target.get('attempt')),true,true);
        } else if (pinned && selectedId && mode === 'auto') {
            return; // 自动刷新时保留正在阅读的展开节点。
        } else if (pinned && target.has('turn')) {
            await selectTurn(target.get('turn'),Number(target.get('attempt')));
        } else if (rows.length) {
            const first = rows[0];
            if (first.execution_id !== selectedId || mode !== 'auto') await selectTurn(first.turn_id,first.attempt_no);
        } else {
            ++selection;
            selectedId = null;
            history.replaceState(null,'',location.pathname);
            el('detail').replaceChildren(element('p','empty','完成一次对话，或调整时间范围和筛选条件。'));
        }
    } catch (err) {
        if (current === request) {
            el('error').textContent = err.message;
            el('error').hidden = false;
            el('updated').textContent = '刷新失败';
        }
    } finally {
        if (current === request) el('refresh').disabled = el('more').disabled = false;
    }
}

async function init() {
    try {
        if (!(await get('access')).enabled) {
            el('dashboard').hidden = true;
            el('setup').hidden = false;
            return;
        }
    } catch (err) {
        el('error').textContent = err.message;
        el('error').hidden = false;
        el('refresh').onclick = () => location.reload();
        return;
    }
    el('refresh').onclick = () => refresh();
    el('more').onclick = () => refresh('more');
    for (const id of ['hours','agent','status']) el(id).onchange = () => refresh('filter');
    setInterval(() => {
        if (el('auto').checked && !document.hidden && !el('refresh').disabled) refresh('auto');
    },30000);
    await refresh('initial');
}
init();
