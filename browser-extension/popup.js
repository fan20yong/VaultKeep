const statusText = document.getElementById("status-text");
const settingsPanel = document.getElementById("settings-panel");
const toggleSettingsBtn = document.getElementById("toggle-settings");
const inputPort = document.getElementById("input-port");
const inputToken = document.getElementById("input-token");
const btnSaveConfig = document.getElementById("btn-save-config");
const configMsg = document.getElementById("config-msg");
const pendingPanel = document.getElementById("pending-panel");
const pendingInfo = document.getElementById("pending-info");
const btnSavePending = document.getElementById("btn-save-pending");
const btnDismissPending = document.getElementById("btn-dismiss-pending");
const currentHostEl = document.getElementById("current-host");
const matchesList = document.getElementById("matches-list");
const emptyState = document.getElementById("empty-state");
const toastEl = document.getElementById("toast");
const diagnosePanel = document.getElementById("diagnose-panel");
const toggleDiagnoseBtn = document.getElementById("toggle-diagnose");
const diagSummary = document.getElementById("diag-summary");
const diagChecks = document.getElementById("diag-checks");
const ruleNeverPrompt = document.getElementById("rule-never-prompt");
const ruleManualOnly = document.getElementById("rule-manual-only");
const ruleDisableAutofill = document.getElementById("rule-disable-autofill");
const btnSaveRule = document.getElementById("btn-save-rule");
const ruleMsg = document.getElementById("rule-msg");

let activeTab = null;
let pendingCapture = null;
let currentSiteKey = "";
let currentTargetUrl = "";
let currentRule = null;

function showToast(text) {
  toastEl.textContent = text;
  toastEl.classList.remove("hidden");
  setTimeout(() => toastEl.classList.add("hidden"), 2200);
}

toggleSettingsBtn.addEventListener("click", () => {
  settingsPanel.classList.toggle("hidden");
});

toggleDiagnoseBtn.addEventListener("click", () => {
  const willShow = diagnosePanel.classList.contains("hidden");
  diagnosePanel.classList.toggle("hidden");
  if (willShow) loadDiagnosis().catch(() => {});
});

btnSaveConfig.addEventListener("click", async () => {
  const port = Number(inputPort.value) || 19443;
  const token = inputToken.value.trim();
  await chrome.storage.local.set({ bridgePort: port, bridgeToken: token });
  configMsg.textContent = "已保存，正在测试连接…";
  await refreshAll();
});

btnDismissPending.addEventListener("click", () => {
  chrome.runtime.sendMessage(
    { type: "DISMISS_PENDING_CAPTURE", tabId: activeTab?.id ?? null, captureId: pendingCapture?.id ?? null },
    () => {
      pendingCapture = null;
      pendingPanel.classList.add("hidden");
    }
  );
});

btnSavePending.addEventListener("click", () => {
  if (!pendingCapture) return;
  chrome.runtime.sendMessage(
    {
      type: "SAVE_CAPTURED_CREDENTIAL",
      tabId: activeTab?.id ?? null,
      captureId: pendingCapture.id,
      origin: pendingCapture.origin,
      confirmRedirect: pendingCapture.redirected === true
    },
    async (resp) => {
      if (resp?.ok) {
        showToast(resp.data?.message || "已保存到 VaultKeep");
        pendingCapture = null;
        pendingPanel.classList.add("hidden");
        await refreshCandidates();
      } else {
        showToast(`保存失败：${resp?.error || "未知错误"}`);
      }
    }
  );
});

async function loadConfig() {
  const data = await chrome.storage.local.get(["bridgePort", "bridgeToken"]);
  inputPort.value = data.bridgePort || 19443;
  inputToken.value = data.bridgeToken || "";
  if (!data.bridgeToken) {
    settingsPanel.classList.remove("hidden");
  }
}

async function refreshPending() {
  const resp = await chrome.runtime.sendMessage({
    type: "GET_PENDING_CAPTURE",
    tabId: activeTab?.id ?? null
  });
  pendingCapture = resp?.pending || null;
  if (pendingCapture) {
    pendingPanel.classList.remove("hidden");
    const rec = pendingCapture;
    const host = document.createElement("strong");
    host.textContent = rec.origin;
    const details = document.createElement("div");
    details.textContent = `${rec.isUpdate ? "更新" : "新增"} · ${rec.vaultName} · ${rec.username || "未识别账号"}`;
    pendingInfo.replaceChildren(host, details);
    if (rec.redirected) {
      const note = document.createElement("div");
      note.className = "redirect-note";
      note.textContent = "页面已跳转。请核对上方原登录网站，确认后只会保存到该网站。";
      pendingInfo.appendChild(note);
    }
    btnSavePending.textContent = rec.redirected ? "确认保存到原网站" : "加密保存到密码库";
  } else {
    pendingPanel.classList.add("hidden");
  }
}

/**
 * 向目标标签页索取当前文档上下文（origin / url / documentToken）。
 * 拿不到上下文（内容脚本未注入、页面已切换）时返回 null，调用方必须中止操作（C05）。
 */
async function queryPageContext(tabId) {
  if (tabId == null) return null;
  try {
    const resp = await chrome.tabs.sendMessage(tabId, { type: "GET_PAGE_CONTEXT" });
    if (!resp || resp.ok === false || !resp.origin || !resp.documentToken) return null;
    return { origin: resp.origin, url: resp.url || "", documentToken: resp.documentToken };
  } catch (_) {
    return null;
  }
}

function originOf(rawUrl) {
  try {
    return new URL(rawUrl).origin;
  } catch (_) {
    return "";
  }
}

/**
 * 每次用户点击操作前重新核实当前活动标签页 URL，避免切页后跨站误填。
 */
async function revealForCurrentTab(uuid, field = null) {
  const [freshTab] = await chrome.tabs.query({ active: true, currentWindow: true });
  if (!freshTab?.url || !/^https?:\/\//.test(freshTab.url)) {
    showToast("当前标签页已切换，操作已取消");
    return null;
  }
  // 先向页面索取真实文档上下文，再拿它去取密
  const pageContext = await queryPageContext(freshTab.id);
  if (!pageContext) {
    showToast("无法确认当前页面上下文，操作已取消");
    return null;
  }
  const tabOrigin = originOf(freshTab.url);
  if (!tabOrigin || tabOrigin !== pageContext.origin) {
    showToast("标签页与页面来源不一致，已拦截取值");
    return null;
  }
  const resp = await chrome.runtime.sendMessage({
    type: field ? "COPY_CREDENTIAL" : "REVEAL_CREDENTIAL", field,
    uuid,
    url: pageContext.url || freshTab.url,
    origin: pageContext.origin
  });
  if (!resp?.ok) {
    showToast(resp?.error || "按需取值被拒绝");
    return null;
  }
  if (field) return resp.data?.copied === true;
  return { tab: freshTab, cred: resp.data, pageContext };
}

function setRuleCheckboxes(rule) {
  ruleNeverPrompt.checked = !!rule?.neverPromptSave;
  ruleManualOnly.checked = !!rule?.manualFillOnly;
  ruleDisableAutofill.checked = !!rule?.disableAutofill;
}

function renderDiagnosis(report) {
  diagChecks.innerHTML = "";
  const checks = Array.isArray(report?.checks) ? report.checks : [];
  for (const check of checks) {
    const li = document.createElement("li");
    li.className = check?.passed ? "diag-row pass" : "diag-row fail";

    const mark = document.createElement("span");
    mark.className = "diag-mark";
    mark.textContent = check?.passed ? "✓" : "✗";
    li.appendChild(mark);

    const text = document.createElement("div");
    text.className = "diag-text";
    const label = document.createElement("div");
    label.className = "diag-label";
    label.textContent = check?.label || "";
    text.appendChild(label);
    if (check?.detail) {
      const detail = document.createElement("div");
      detail.className = "diag-detail";
      detail.textContent = check.detail;
      text.appendChild(detail);
    }
    li.appendChild(text);
    diagChecks.appendChild(li);
  }
  diagSummary.textContent = report?.summary || "";
  diagSummary.className = report ? "diag-summary" : "diag-summary hidden";
}

async function findRuleForSiteKey(siteKey) {
  if (!siteKey) return null;
  const resp = await chrome.runtime.sendMessage({ type: "GET_SITE_RULES" });
  const rules = resp?.ok && Array.isArray(resp.data?.rules) ? resp.data.rules : [];
  return rules.find((r) => r && r.siteKey === siteKey) || null;
}

/**
 * 诊断卡片：一次性展示「为什么没填充」的逐项清单，并回填本站点已有规则。
 * 诊断接口在密码库锁定状态下同样返回 200，便于用户一眼看清原因。
 */
async function loadDiagnosis() {
  if (!activeTab?.url || !/^https?:\/\//.test(activeTab.url)) {
    currentSiteKey = "";
    currentRule = null;
    diagChecks.innerHTML = "";
    diagSummary.textContent = "请切换到具体登录网页后再诊断";
    setRuleCheckboxes(null);
    return;
  }

  const pageContext = await queryPageContext(activeTab.id);
  currentTargetUrl = pageContext?.url || activeTab.url;
  try {
    currentSiteKey = new URL(currentTargetUrl).hostname.replace(/^www\./, "");
  } catch (_) {
    currentSiteKey = "";
  }

  const resp = await chrome.runtime.sendMessage({ type: "DIAGNOSE_AUTOFILL", url: currentTargetUrl });
  if (!resp?.ok) {
    diagChecks.innerHTML = "";
    diagSummary.textContent = resp?.error || "无法获取诊断报告（请先启动桌面端并完成配对）";
    setRuleCheckboxes(null);
    currentRule = null;
    return;
  }

  const report = resp.data || {};
  if (typeof report.normalizedHost === "string" && report.normalizedHost) {
    currentSiteKey = report.normalizedHost;
  }
  renderDiagnosis(report);

  // 优先使用服务端「当前生效规则」，否则按 siteKey 在规则表里查找
  let rule = report.activeRule || (await findRuleForSiteKey(currentSiteKey));
  currentRule = rule || null;
  setRuleCheckboxes(currentRule);
}

/** 无匹配账号 / 被规则拦截时自动展开诊断卡片，让用户一眼看到原因。 */
function revealDiagnose() {
  if (!diagnosePanel.classList.contains("hidden")) return;
  diagnosePanel.classList.remove("hidden");
  loadDiagnosis().catch(() => {});
}

btnSaveRule.addEventListener("click", async () => {
  if (!currentSiteKey) {
    ruleMsg.textContent = "当前页面不是可识别的网页站点，无法保存规则";
    return;
  }
  const base = currentRule && typeof currentRule === "object" ? currentRule : {};
  const rule = {
    siteKey: currentSiteKey,
    // 保留桌面端已设置的首选账号与关联域名，避免扩展端把已有偏好覆盖为空
    preferredEntryUuid: typeof base.preferredEntryUuid === "string" ? base.preferredEntryUuid : "",
    linkedDomains: Array.isArray(base.linkedDomains) ? base.linkedDomains : [],
    neverPromptSave: ruleNeverPrompt.checked,
    manualFillOnly: ruleManualOnly.checked,
    disableAutofill: ruleDisableAutofill.checked,
    updatedAtEpochMillis: Date.now()
  };
  const resp = await chrome.runtime.sendMessage({ type: "SAVE_SITE_RULE", rule });
  if (resp?.ok) {
    currentRule = resp.data?.rule || rule;
    ruleMsg.textContent = `已保存 ${currentSiteKey} 的站点规则`;
    showToast("站点规则已保存到 VaultKeep");
    await refreshCandidates();
  } else {
    ruleMsg.textContent = resp?.error || "规则保存失败（桌面端未响应）";
  }
});

async function refreshCandidates() {
  if (!activeTab?.url || !/^https?:\/\//.test(activeTab.url)) {
    currentHostEl.textContent = "非网页标签";
    matchesList.innerHTML = "";
    emptyState.classList.remove("hidden");
    emptyState.textContent = "请切换到具体登录网页使用自动填充";
    return;
  }

  try {
    currentHostEl.textContent = new URL(activeTab.url).hostname;
  } catch (_) {
    currentHostEl.textContent = activeTab.url;
  }

  const pageContext = await queryPageContext(activeTab.id);
  const candidateUrl = pageContext?.url || activeTab.url;
  const candidateOrigin = pageContext?.origin || originOf(activeTab.url);

  // 两段式协议第 1 步：仅请求脱敏候选（不传输任何明文密码）
  const resp = await chrome.runtime.sendMessage({
    type: "GET_CANDIDATES",
    url: candidateUrl,
    origin: candidateOrigin
  });
  matchesList.innerHTML = "";
  if (!resp?.ok) {
    emptyState.classList.remove("hidden");
    emptyState.textContent = resp?.error || "无法读取匹配候选";
    return;
  }

  const candidates = resp.data?.candidates || [];
  if (resp.data?.disableAutofill) {
    emptyState.classList.remove("hidden");
    emptyState.textContent = "站点规则已禁止此网站自动填充（可在「诊断 / 规则」中取消）";
    revealDiagnose();
    return;
  }
  if (candidates.length === 0) {
    emptyState.classList.remove("hidden");
    emptyState.textContent = "当前网站暂无已保存的账号（直接登录即可自动弹窗保存）";
    revealDiagnose();
    return;
  }

  emptyState.classList.add("hidden");
  if (resp.data?.manualFillOnly) {
    const note = document.createElement("div");
    note.className = "rule-note";
    note.textContent = "本站点已设为「仅手动填充」，快捷键 Alt+Shift+L 不会直接填入";
    matchesList.appendChild(note);
  }
  for (const item of candidates) {
    const card = document.createElement("div");
    card.className = "entry";

    const title = document.createElement("div");
    title.className = "entry-title";
    title.textContent = item.title;
    card.appendChild(title);

    const user = document.createElement("div");
    user.className = "entry-user";
    user.textContent = item.maskedUsername;
    card.appendChild(user);

    if (item.hasTotp) {
      const totpPill = document.createElement("div");
      totpPill.className = "totp-pill";
      totpPill.textContent = "2FA 动态码 · 点击按需获取并复制";
      totpPill.addEventListener("click", async () => {
        if (await revealForCurrentTab(item.uuid, "totp")) showToast("验证码已复制，遵循桌面端清理设置");
      });
      card.appendChild(totpPill);
    }

    const actions = document.createElement("div");
    actions.className = "entry-actions";

    const fillBtn = document.createElement("button");
    fillBtn.className = "btn primary";
    fillBtn.textContent = item.hasTotp ? "一键填入(含2FA)" : "一键填入网页";
    fillBtn.addEventListener("click", async () => {
      const res = await revealForCurrentTab(item.uuid);
      if (!res) return;
      chrome.tabs.sendMessage(
        res.tab.id,
        {
          type: "FILL_CREDENTIALS",
          payload: {
            username: res.cred.username,
            password: res.cred.password,
            totpCode: res.cred.totpCode || "",
            expectedOrigin: res.pageContext.origin,
            expectedDocumentToken: res.pageContext.documentToken
          }
        },
        (fillRes) => {
          if (chrome.runtime.lastError || !fillRes?.ok) {
            if (
              fillRes?.error === "origin_mismatch" ||
              (typeof fillRes?.error === "string" && fillRes.error.includes("页面来源或文档上下文已变化"))
            ) {
              showToast("页面来源或文档上下文已变化，已安全拦截填充");
            } else {
              showToast("当前页面未检测到可填表单，请点「复制密码」");
            }
          } else {
            showToast(`已安全填入 ${fillRes.filledCount} 个输入框`);
          }
        }
      );
    });
    actions.appendChild(fillBtn);

    const copyBtn = document.createElement("button");
    copyBtn.className = "btn secondary";
    copyBtn.textContent = "复制密码";
    copyBtn.addEventListener("click", async () => {
      if (await revealForCurrentTab(item.uuid, "password")) showToast("密码已复制，遵循桌面端清理设置");
    });
    actions.appendChild(copyBtn);

    card.appendChild(actions);
    matchesList.appendChild(card);
  }
}

async function refreshAll() {
  const status = await chrome.runtime.sendMessage({ type: "GET_STATUS" });
  if (status?.ok) {
    if (status.data?.unlocked) {
      statusText.textContent = `已连接(v${status.data.protocolVersion || 2}) · ${status.data.vaultName}（${status.data.entryCount} 条）`;
      statusText.className = "subtitle ok";
      configMsg.textContent = "连接正常（两段式安全协议已启用）";
    } else {
      statusText.textContent = "已连接桌面端（当前已锁定，请先解锁）";
      statusText.className = "subtitle err";
      configMsg.textContent = "已连上桌面端，但密码库处于锁定状态";
    }
  } else {
    statusText.textContent = status?.error || "未连接桌面端";
    statusText.className = "subtitle err";
    configMsg.textContent = status?.error || "连接失败";
  }

  await refreshPending();
  // 诊断卡片已展开时同步刷新，否则保持折叠（无匹配账号时由 refreshCandidates 自动展开）
  const diagnoseVisible = !diagnosePanel.classList.contains("hidden");
  await refreshCandidates();
  if (diagnoseVisible) await loadDiagnosis();
}

// Listen only for a change signal, then request a redacted summary for this tab.
chrome.runtime.onMessage.addListener((msg, sender) => {
  if (sender.id === chrome.runtime.id && !sender.tab &&
      msg?.type === "PENDING_CHANGED" && msg.tabId === activeTab?.id) refreshPending();
});

(async () => {
  const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
  activeTab = tabs[0] || null;
  await loadConfig();
  await refreshPending();
  await refreshAll();
})();
