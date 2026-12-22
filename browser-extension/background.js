// VaultKeep Browser Extension v2.2.3 - Background Service Worker (Manifest V3)
// 两段式安全协议：
// 1. 仅获取脱敏候选（/api/candidates），绝不批量拉取明文密码；
// 2. 仅在用户显式点击某条记录时按当前页面域名单条取值（/api/reveal）；
// 3. 密码捕获查重走 /api/check-duplicate，密码不离开本地 VaultKeep；
// 4. v2.0 新增：自动填充诊断（/api/diagnose）、站点规则读写（/api/site-rules）、
//    Alt+Shift+L 快捷键一键填充（同样先核对页面 origin + documentToken 再取值）。

const DEFAULT_PORT = 19443;
const PENDING_TTL_MS = 90_000;
const storageReady = chrome.storage.local?.setAccessLevel?.({ accessLevel: "TRUSTED_CONTEXTS" });

async function getBridgeConfig() {
  await storageReady;
  const data = await chrome.storage.local.get(["bridgePort", "bridgeToken"]);
  return {
    port: Number(data.bridgePort) || DEFAULT_PORT,
    token: (data.bridgeToken || "").trim()
  };
}

async function callBridge(path, method = "GET", bodyObj = null) {
  const { port, token } = await getBridgeConfig();
  if (!Number.isInteger(port) || port < 1 || port > 65535) return { ok: false, error: "端口无效" };
  if (!token) {
    return { ok: false, status: 0, error: "请先在扩展弹窗中粘贴 VaultKeep 桌面端的配对令牌" };
  }
  const url = `http://127.0.0.1:${port}${path}`;
  try {
    const opts = {
      method, redirect: "error", cache: "no-store", signal: AbortSignal.timeout(15000),
      headers: {
        "X-VaultKeep-Bridge-Token": token
      }
    };
    if (bodyObj !== null) {
      opts.headers["Content-Type"] = "application/json";
      opts.body = JSON.stringify(bodyObj);
    }
    const resp = await fetch(url, opts);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      return {
        ok: false,
        status: resp.status,
        error: data.error || data.message || `HTTP ${resp.status}`
      };
    }
    return { ok: true, status: resp.status, data };
  } catch (e) {
    return {
      ok: false,
      status: 0,
      error: "无法连接到本机 VaultKeep 桌面端（请先启动并解锁 VaultKeep.exe）"
    };
  }
}

// C04：每个标签页的待保存凭据写入独立存储键，避免共享对象读改写造成的丢失更新。
// 同一 tabId 的 set/get/clear 由内存 Promise 队列串行化，消除「取消 vs 保存」竞态。
const PENDING_KEY_PREFIX = "vk_pending_tab_";

const tabLocks = new Map();

function pendingKeyForTab(tabId) {
  return `${PENDING_KEY_PREFIX}${tabId}`;
}

function withTabLock(tabId, fn) {
  const key = String(tabId);
  const prev = tabLocks.get(key) || Promise.resolve();
  // 前一个任务无论成功或失败都不阻塞后续任务
  const run = prev.then(() => fn(), () => fn());
  const settled = run.then(() => {}, () => {});
  tabLocks.set(key, settled);
  settled.then(() => {
    if (tabLocks.get(key) === settled) tabLocks.delete(key);
  });
  return run;
}

function safeOriginOf(rawUrl) {
  try {
    return new URL(rawUrl).origin;
  } catch (_) {
    return "";
  }
}

function redactCapture(rec) {
  if (!rec) return null;
  return {
    id: rec.id,
    tabId: rec.tabId,
    origin: rec.origin,
    url: rec.url,
    title: rec.title,
    vaultName: rec.vaultName,
    username: rec.username ? Array.from(rec.username)[0] + "•••" + (Array.from(rec.username).length > 3 ? Array.from(rec.username).pop() : "") : "",
    passwordLength: (rec.password || "").length,
    isUpdate: !!rec.isUpdate,
    capturedAt: rec.capturedAt,
    documentToken: rec.documentToken || ""
  };
}

function newCaptureId() {
  try {
    if (globalThis.crypto && typeof crypto.randomUUID === "function") {
      return crypto.randomUUID();
    }
  } catch (_) {}
  return `vk_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`;
}

// Keep the badge scoped to the source tab. No site, account or password in the badge.
async function pendingBadge(tabId, visible) {
  if (chrome.runtime.sendMessage) {
    chrome.runtime.sendMessage({type:"PENDING_CHANGED", tabId}).catch(() => {});
  }
  if (!chrome.action) return;
  try {
    if (visible) await chrome.action.setBadgeBackgroundColor({tabId, color: "#087C75"});
    await chrome.action.setBadgeText({tabId, text: visible ? "1" : ""});
    await chrome.action.setTitle({tabId, title: visible ? "VaultKeep · 有一条登录信息待确认" : "VaultKeep 密匣"});
  } catch (_) { /* tab closed */ }
}

async function dropPending(tabId, key) {
  await chrome.storage.session.remove(key);
  await pendingBadge(tabId, false);
  if (chrome.alarms?.clear) await chrome.alarms.clear(key);
}

async function readPendingForTab(tabId) {
  const key = pendingKeyForTab(tabId);
  const res = await chrome.storage.session.get(key);
  const rec = res && res[key];
  if (!rec || typeof rec !== "object") return null;
  if (!rec.capturedAt || Date.now() < rec.capturedAt || Date.now() - rec.capturedAt >= PENDING_TTL_MS) {
    await dropPending(tabId, key);
    return null;
  }
  return rec;
}

function setPendingCaptureForTab(tabId, capture) {
  if (tabId == null) return Promise.resolve(null);
  const payload = capture && typeof capture === "object" ? { ...capture } : {};
  return withTabLock(tabId, async () => {
    const record = {
      ...payload,
      id: newCaptureId(),
      tabId,
      origin: safeOriginOf(payload.url),
      capturedAt: Date.now()
    };
    const key = pendingKeyForTab(tabId);
    await chrome.storage.session.set({ [key]: record });
    if (chrome.alarms) await chrome.alarms.create(key, { when: record.capturedAt + PENDING_TTL_MS });
    if (record.saveTicket) await pendingBadge(tabId, true);
    return record;
  });
}

function getPendingCaptureForTab(tabId) {
  if (tabId == null) return Promise.resolve(null);
  return withTabLock(tabId, () => readPendingForTab(tabId));
}

function clearPendingCaptureForTab(tabId, captureId = null) {
  if (tabId == null) return Promise.resolve();
  return withTabLock(tabId, async () => {
    const key = pendingKeyForTab(tabId);
    const existing = await readPendingForTab(tabId);
    if (!existing) return;
    // 过期的取消请求不得覆盖更新的记录
    if (captureId && existing.id !== captureId) return;
    await dropPending(tabId, key);
  });
}

// MV3 workers can be suspended. Wake on expiry and recheck after every restart.
if (chrome.alarms) {
  chrome.alarms.onAlarm.addListener(({name}) => {
    if (name.startsWith(PENDING_KEY_PREFIX)) getPendingCaptureForTab(Number(name.slice(PENDING_KEY_PREFIX.length))).catch(() => {});
  });
  chrome.storage.session.get(null).then(async records => {
    for (const key of Object.keys(records).filter(k => k.startsWith(PENDING_KEY_PREFIX))) {
      const id = Number(key.slice(PENDING_KEY_PREFIX.length));
      await withTabLock(id, async () => {
        const record = await readPendingForTab(id);
        if (record) {
          await chrome.alarms.create(key, { when: record.capturedAt + PENDING_TTL_MS });
          if (record.saveTicket) await pendingBadge(id, true);
        }
      });
    }
  }).catch(() => {});
}

// Only a signed capture can survive a cross-origin redirect, and only the
// extension popup can confirm it there. No payload is pushed to a web page.
const checking = new Map();
chrome.tabs.onRemoved.addListener((tabId) => {
  checking.delete(tabId);
  clearPendingCaptureForTab(tabId).catch(() => {});
});

async function notifyPending(tabId) {
  const rec = await getPendingCaptureForTab(tabId);
  if (!rec?.saveTicket) return;
  const tab = await chrome.tabs.get(tabId);
  if (safeOriginOf(tab.url) === rec.origin) {
    await sendToTab(tabId, {type: "REFRESH_PENDING_CAPTURE"});
  }
}

chrome.tabs.onUpdated.addListener((tabId, changeInfo) => {
  if (!changeInfo.url && changeInfo.status !== "complete") return;
  (async () => {
    const rec = await getPendingCaptureForTab(tabId);
    if (!rec) return;
    if (rec.saveTicket) await notifyPending(tabId);
    else if (changeInfo.url && safeOriginOf(changeInfo.url) !== rec.origin) {
      await clearPendingCaptureForTab(tabId, rec.id);
    }
  })().catch(() => {});
});

const QUICK_FILL_COMMAND = "quick-fill-vaultkeep";

async function sendToTab(tabId, message) {
  try {
    return await chrome.tabs.sendMessage(tabId, message);
  } catch (_) {
    return null;
  }
}

/**
 * 快捷键一键填充：候选 -> 单条取值 -> 填表。
 * 每一步都复用既有的 C05 防线（先取页面真实文档上下文，校验 origin 与 documentToken）。
 */
async function quickFillActiveTab() {
  if (!chrome.tabs || typeof chrome.tabs.query !== "function") return;
  const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
  const tab = tabs && tabs[0];
  if (!tab || tab.id == null || !tab.url || !/^https?:\/\//i.test(tab.url)) return;

  const pageContext = await sendToTab(tab.id, { type: "GET_PAGE_CONTEXT" });
  if (!pageContext || pageContext.ok === false || !pageContext.origin || !pageContext.documentToken) return;
  if (safeOriginOf(tab.url) !== pageContext.origin) return;

  const url = pageContext.url || tab.url;
  const candRes = await callBridge("/api/candidates", "POST", { url, origin: pageContext.origin });
  if (!candRes.ok) return;
  // 站点规则要求「禁止自动填充」或「仅手动填充」时，快捷键必须安静地放弃
  if (candRes.data?.disableAutofill || candRes.data?.manualFillOnly) return;
  const first = (candRes.data?.candidates || [])[0];
  if (!first) return;

  const revealRes = await callBridge("/api/reveal", "POST", {
    uuid: first.uuid,
    url,
    origin: pageContext.origin
  });
  if (!revealRes.ok || !revealRes.data) return;

  await sendToTab(tab.id, {
    type: "FILL_CREDENTIALS",
    payload: {
      username: revealRes.data.username,
      password: revealRes.data.password,
      totpCode: revealRes.data.totpCode || "",
      expectedOrigin: pageContext.origin,
      expectedDocumentToken: pageContext.documentToken
    }
  });
}

// 沙箱测试（tab171.cjs / tab180.cjs）未 mock chrome.commands，必须严格防护
if (chrome.commands && chrome.commands.onCommand) {
  chrome.commands.onCommand.addListener((command) => {
    if (command !== QUICK_FILL_COMMAND) return;
    quickFillActiveTab().catch(() => {});
  });
}

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  (async () => {
    const popup = sender.id === chrome.runtime.id && sender.url === chrome.runtime.getURL("popup.html");
    const page = sender.id === chrome.runtime.id && sender.tab?.id != null && sender.frameId === 0 &&
      /^https?:\/\//i.test(sender.url || "") && safeOriginOf(sender.url) === safeOriginOf(sender.tab.url);
    const pageActions = ["CREDENTIAL_CAPTURED", "GET_PENDING_CAPTURE", "DISMISS_PENDING_CAPTURE", "SAVE_CAPTURED_CREDENTIAL"];
    if (!popup && !(page && pageActions.includes(msg?.type))) {
      sendResponse({ok:false, error:"请求来源未授权"}); return;
    }
    if (["REVEAL_CREDENTIAL", "COPY_CREDENTIAL", "GET_CANDIDATES", "DIAGNOSE_AUTOFILL"].includes(msg?.type)) {
      const [tab] = await chrome.tabs.query({active:true, currentWindow:true});
      if (!tab?.url || !/^https?:\/\//i.test(tab.url) || safeOriginOf(tab.url) !== safeOriginOf(msg.url)) {
        sendResponse({ok:false, error:"当前网站已变化"}); return;
      }
    }
    switch (msg?.type) {
      case "GET_STATUS": {
        sendResponse(await callBridge("/api/status", "GET"));
        break;
      }

      case "GET_CANDIDATES": {
        sendResponse(
          await callBridge("/api/candidates", "POST", {
            url: msg.url,
            origin: msg.origin || safeOriginOf(msg.url)
          })
        );
        break;
      }

      case "COPY_CREDENTIAL": {
        sendResponse(await callBridge("/api/copy", "POST", {uuid:msg.uuid, url:msg.url, field:msg.field}));
        break;
      }
      case "REVEAL_CREDENTIAL": {
        sendResponse(
          await callBridge("/api/reveal", "POST", {
            uuid: msg.uuid,
            url: msg.url,
            origin: msg.origin || safeOriginOf(msg.url)
          })
        );
        break;
      }

      case "DIAGNOSE_AUTOFILL": {
        sendResponse(await callBridge("/api/diagnose", "POST", { url: msg.url }));
        break;
      }

      case "GET_SITE_RULES": {
        sendResponse(await callBridge("/api/site-rules", "GET"));
        break;
      }

      case "SAVE_SITE_RULE": {
        if (!msg.rule) {
          sendResponse({ ok: false, status: 0, error: "缺少站点规则内容" });
          break;
        }
        sendResponse(await callBridge("/api/site-rules", "POST", msg.rule));
        break;
      }

      case "CREDENTIAL_CAPTURED": {
        const { url, title, username, password, origin, documentToken } = msg.payload || {};
        const senderTabId = sender?.tab?.id ?? null;
        if (!url || !password || senderTabId == null) {
          sendResponse({ shouldPrompt: false });
          break;
        }
        // 捕获来源必须与发送方标签页同源，防止他站监听冒名提交（C05）
        const payloadOrigin = origin || safeOriginOf(url);
        const senderOrigin = sender?.tab?.url ? safeOriginOf(sender.tab.url) : "";
        if (!page || !documentToken || payloadOrigin !== safeOriginOf(url) || payloadOrigin !== senderOrigin) {
          sendResponse({ shouldPrompt: false, reason: "origin_mismatch" });
          break;
        }
        // 只向配对的本机接口提交查重请求
        const attempt = Symbol();
        checking.set(senderTabId, attempt);
        const dupRes = await callBridge("/api/check-duplicate", "POST", {
          url,
          username: username || "",
          password
        });
        if (checking.get(senderTabId) !== attempt) {
          sendResponse({shouldPrompt:false}); break;
        }
        checking.delete(senderTabId);
        if (!dupRes.ok || (!dupRes.data?.saveTicket && dupRes.data?.status !== "never_prompt")) {
          sendResponse({shouldPrompt:false}); break;
        }
        let isUpdate = false;
        if (dupRes.ok) {
          if (dupRes.data?.status === "exact_match") {
            sendResponse({ shouldPrompt: false, reason: "already_saved" });
            break;
          }
          // 站点规则「永不提示保存」：命中即静默丢弃，绝不打扰用户
          if (dupRes.data?.status === "never_prompt") {
            sendResponse({ shouldPrompt: false, reason: "never_prompt_rule" });
            break;
          }
          isUpdate = dupRes.data?.status === "password_changed";
        }
        const stored = await setPendingCaptureForTab(senderTabId, {
          url,
          title: title || new URL(url).hostname,
          username: username || "",
          password,
          isUpdate, saveTicket: dupRes.data.saveTicket, vaultName: dupRes.data.vaultName,
          // 同源登录跳转允许切换文档，保存时校验当前标签页、来源、记录 ID 和桌面签发的凭证。
          documentToken: typeof documentToken === "string" ? documentToken : "",
          origin: payloadOrigin
        });
        // A redirect can finish before the desktop check. Wake a new document
        // even if the original sendResponse receiver has already been destroyed.
        notifyPending(senderTabId).catch(() => {});
        // 仅返回脱敏摘要给内容脚本，明文密码绝不离开后台会话存储（C04）
        sendResponse({ shouldPrompt: true, pending: redactCapture(stored) });
        break;
      }

      case "GET_PENDING_CAPTURE": {
        const targetTabId = popup ? msg.tabId : sender.tab.id;
        const rec = await getPendingCaptureForTab(targetTabId);
        const tab = rec && await chrome.tabs.get(targetTabId);
        const sameSite = rec && safeOriginOf(tab?.url) === rec.origin;
        const valid = rec && (popup ? tab?.active && (sameSite || !!rec.saveTicket)
                                    : sameSite && safeOriginOf(sender.url) === rec.origin);
        sendResponse({pending: valid ? {...redactCapture(rec), redirected: !sameSite} : null});
        break;
      }

      case "DISMISS_PENDING_CAPTURE": {
        const targetTabId = popup ? msg.tabId : sender.tab.id;
        const rec = await getPendingCaptureForTab(targetTabId);
        if (!rec || msg.captureId !== rec.id || (!popup && safeOriginOf(sender.url) !== rec.origin)) {
          sendResponse({ok:false}); break;
        }
        await clearPendingCaptureForTab(targetTabId, rec.id);
        if (popup) sendToTab(targetTabId, {type:"REFRESH_PENDING_CAPTURE"});
        sendResponse({ ok: true });
        break;
      }

      case "SAVE_CAPTURED_CREDENTIAL": {
        const targetTabId = popup ? msg.tabId : sender.tab.id;
        const captureId = msg.captureId || msg.payload?.id || null;
        const rec = await getPendingCaptureForTab(targetTabId);
        if (!rec || !captureId || rec.id !== captureId || !rec.saveTicket) {
          sendResponse({ ok: false, error: "待保存记录已过期或所属标签页已变化，请重新提交登录表单" });
          break;
        }
        const active = await chrome.tabs.get(targetTabId);
        const sameSite = safeOriginOf(active.url) === rec.origin;
        const authorized = popup
          ? msg.origin === rec.origin && (sameSite || msg.confirmRedirect === true)
          : sameSite && safeOriginOf(sender.url) === rec.origin && !!msg.documentToken;
        if (!active.active || !authorized) {
          sendResponse({ok:false, error:"活动页面已变化，请在扩展中核对原登录网站"}); break;
        }
        const saveRes = await callBridge("/api/save", "POST", {
          title: rec.title || "",
          url: rec.url,
          username: rec.username || "",
          password: rec.password, saveTicket: rec.saveTicket
        });
        if (!saveRes.ok || saveRes.data?.saved !== true) {
          if ([401, 409, 423].includes(saveRes.status)) await clearPendingCaptureForTab(targetTabId, rec.id);
          sendResponse({ok:false, error:saveRes.error || saveRes.data?.message || "未确认保存，请重试"});
          break;
        }
        await clearPendingCaptureForTab(targetTabId, rec.id);
        if (popup && sameSite) sendToTab(targetTabId, {type:"REFRESH_PENDING_CAPTURE"});
        sendResponse(saveRes);
        break;
      }

      default:
        sendResponse({ ok: false, error: "unknown_message" });
    }
  })().catch(() => sendResponse({ok:false,error:"操作中断，请重新确认当前页面"}));
  return true;
});

// 兼容非扩展环境（Node / vm 沙箱）下的直接加载，供自动化测试断言导出行为
if (typeof module === "object" && module && module.exports) {
  module.exports = {
    pendingKeyForTab,
    withTabLock,
    setPendingCaptureForTab,
    getPendingCaptureForTab,
    clearPendingCaptureForTab,
    redactCapture,
    safeOriginOf
  };
}

