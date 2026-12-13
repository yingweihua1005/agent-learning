(() => {
    const modal = document.querySelector("#memory");
    const content = document.querySelector("#memory-body");
    const status = document.querySelector("#memory-status");
    const labels = {
        "profile.occupation": "职业", "profile.stack": "主要技术栈",
        "preference.code": "代码示例", "preference.language": "回复语言",
        "preference.format": "回答结构", "preference.detail": "详细程度",
        "preference.solution": "方案要求"
    };
    const source = {MANUAL: "手动", TOOL: "对话提取", DISTILL: "会话整理"};
    function add(parent, tag, text) {
        const el = document.createElement(tag);
        if (text) el.textContent = text;
        parent.append(el);
        return el;
    }
    function row() {
        const el = add(content, "div");
        el.className = "memory-row";
        return el;
    }
    function button(parent, label, action, style = "") {
        const el = add(parent, "button", label);
        el.className = style;
        el.onclick = action;
    }
    function select(parent, label, pairs) {
        const el = add(parent, "select");
        el.setAttribute("aria-label", label);
        pairs.forEach(([key, title]) => el.add(new Option(title, key)));
        return el;
    }
    let revision;
    async function load(change, before) {
        content.inert = true;
        status.textContent = "正在同步…";
        try {
            const res = await fetch("/api/memory" + (before ? "?before=" + before : ""), change && {
                method: "POST", headers: {"Content-Type":"application/json", "X-Agent-Request":"1"},
                body: JSON.stringify({...change, revision})
            });
            if (res.status === 409) {
                await load();
                status.textContent = "记忆已变化，已刷新，请重新确认操作。";
                return;
            }
            if (!res.ok) throw new Error();
            const data = await res.json();
            content.replaceChildren();
            if (data.available === false) {
                status.textContent = "当前为单用户兼容模式。管理员配置独立账号后才能开启长期记忆。";
                return;
            }
            revision = data.revision;
            status.textContent = data.enabled ? "已开启 · 仅整理开启后的新对话" : "已暂停 · 不使用或新增长期记忆";
            const controls = row();
            button(controls, data.enabled ? "暂停记忆" : "开启记忆",
                () => load({action: data.enabled ? "PAUSE" : "ENABLE"}), "primary");
            button(controls, "清空并关闭", () => {
                if (confirm("清除所有长期记忆并关闭？原始聊天记录仍会保留。")) load({action:"CLEAR"});
            }, "danger");
            if (data.failed) button(controls, "重试失败任务 (" + data.failed + ")", () => load({action:"RETRY"}));
            add(content,"p","开启后，系统会使用模型从新对话提取稳定属性、偏好与历史事件。删除属性将屏蔽自动写回。删除源会话会移除关联经历，独立偏好仍保留。");
            add(content,"h3","画像和偏好");
            if (data.enabled) {
                const edit = row();
                const key = select(edit, "属性", Object.entries(labels));
                let value;
                key.onchange = () => {
                    value?.remove();
                    value = select(edit,"属性值",data.fields[key.value].map(v=>[v,v]));
                    key.after(value);
                };
                key.onchange();
                button(edit,"保存或更改",()=>load({action:"SET",key:key.value,value:value.value}));
            }
            for (const item of data.items) {
                const r = row(), key = item.memory_key, blocked = item.state === "BLOCKED";
                const name = labels[key] || key;
                add(r,"span",name+" · "+(blocked?"已屏蔽":item.value_text+"（"+source[item.origin]+"）"));
                button(r,blocked?"解除屏蔽":"删除并屏蔽",()=>load({action:blocked?"UNBLOCK":"BLOCK",key}));
            }
            add(content,"h3","历史经历");
            if (!data.episodes.length) add(content,"p","暂无更多经历");
            for (const event of data.episodes) {
                const r = row();
                add(r,"span",event.content);
                button(r,"删除",()=>load({action:"DELETE_EPISODE",id:event.id}),"danger");
            }
            if (before) button(content,"最新",()=>load());
            if (data.episodes.length===30) button(content,"更早的经历",()=>load(null,data.episodes.at(-1).id));
        } catch {
            status.textContent = "同步失败，请重新打开面板确认最新状态。";
        } finally { content.inert = false; }
    }
    document.querySelector("#manage-memory").onclick = () => { modal.showModal(); load(); };
    document.querySelector("#memory-close").onclick = () => modal.close();
})();
