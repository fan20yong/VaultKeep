// VaultKeep Browser Extension - Content Script
// 职责：
// 1. 监测页面密码输入与登录提交（兼容传统 <form> 与 React/Vue SPA 按钮点击），在 Shadow DOM 弹出保存确认条；
// 2. 接收扩展弹窗指令，智能将账号、密码和 TOTP 动态码填入网页表单（兼容受控组件）。

(() => {
  const BANNER_HOST_ID = "vaultkeep-save-banner-host";
  let lastTypedPassword = "";
  let lastTypedUsername = "";
  let lastReportedKey = "";
  let shownCaptureId = null;

  // C05：每个文档实例生成一次性随机令牌，页面跳转 / 文档被替换后令牌必然改变，
  // 用于拒绝「旧弹窗填入新页面」的跨文档误填。
  const documentToken = (() => {
    try {
      if (window.crypto && typeof window.crypto.randomUUID === "function") {
        return window.crypto.randomUUID();
      }
      const bytes = new Uint8Array(16);
      window.crypto.getRandomValues(bytes);
      return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
    } catch (_) {
      return `vk_${Date.now()}_${Math.random().toString(36).slice(2, 12)}`;
    }
  })();

  function isVisibleInput(el) {
    if (!el || el.disabled || el.readOnly) return false;
    const style = window.getComputedStyle(el);
    if (style.display === "none" || style.visibility === "hidden" || style.opacity === "0") {
      return false;
    }
    const rect = el.getBoundingClientRect();
    return rect.width > 10 && rect.height > 10;
  }

  function findPasswordInputs(root = document) {
    return Array.from(root.querySelectorAll('input[type="password"]')).filter(isVisibleInput);
  }

  function looksLikeUsernameInput(el) {
    if (!isVisibleInput(el)) return false;
    const type = (el.type || "text").toLowerCase();
    if (!["text", "email", "tel"].includes(type)) return false;
    const combined = `${el.name || ""} ${el.id || ""} ${el.autocomplete || ""} ${el.placeholder || ""}`.toLowerCase();
    if (/(search|captcha|code|otp|verify|搜索|验证码)/.test(combined)) return false;
    return /(user|email|mail|login|account|phone|mobile|tel|id|账号|用户名|邮箱|手机)/.test(combined) || type === "email";
  }

  function looksLikeOtpInput(el) {
    if (!isVisibleInput(el)) return false;
    const type = (el.type || "text").toLowerCase();
    if (!["text", "tel", "number"].includes(type)) return false;
    const combined = `${el.name || ""} ${el.id || ""} ${el.autocomplete || ""} ${el.placeholder || ""}`.toLowerCase();
    return el.autocomplete === "one-time-code" || /(otp|totp|2fa|mfa|token|authcode|动态码|验证码|口令)/.test(combined);
  }

  function findBestUsernameInput(passwordEl) {
    const scope = passwordEl?.form || document;
    const allInputs = Array.from(scope.querySelectorAll("input"));
    const explicit = allInputs.find(looksLikeUsernameInput);
    if (explicit) return explicit;

    // 回退：找密码框前面最近的一个可见文本/邮箱/手机号输入框
    const idx = allInputs.indexOf(passwordEl);
    for (let i = idx - 1; i >= 0; i--) {
      const candidate = allInputs[i];
      const t = (candidate.type || "text").toLowerCase();
      if (isVisibleInput(candidate) && ["text", "email", "tel"].includes(t)) {
        return candidate;
      }
    }
    return null;
  }

  function setNativeInputValue(input, value) {
    const proto = Object.getPrototypeOf(input);
    const descriptor =
      Object.getOwnPropertyDescriptor(proto, "value") ||
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value");
    if (descriptor && descriptor.set) {
      descriptor.set.call(input, value);
    } else {
      input.value = value;
    }
    input.dispatchEvent(new Event("input", { bubbles: true }));
    input.dispatchEvent(new Event("change", { bubbles: true }));
  }

  function captureFromContainer(container = document) {
    const pwInputs = findPasswordInputs(container);
    const pwEl = pwInputs.find((el) => el.value && el.value.length > 0);
    const password = pwEl ? pwEl.value : lastTypedPassword;
    if (!password) return;

    const userEl = pwEl ? findBestUsernameInput(pwEl) : null;
    const username = (userEl && userEl.value.trim()) || lastTypedUsername.trim();

    const dedupKey = `${location.origin}|${username}|${password}`;
    if (dedupKey === lastReportedKey) return;
    lastReportedKey = dedupKey;
    clearTimeout(captureFromContainer.expiry);
    captureFromContainer.expiry = setTimeout(clearCapture, 90000);

    const cleanTitle = (document.title || "").trim().slice(0, 60) || location.hostname;
    chrome.runtime.sendMessage(
      {
        type: "CREDENTIAL_CAPTURED",
        payload: {
          url: `${location.origin}${location.pathname}`,
          origin: location.origin,
          documentToken,
          title: cleanTitle,
          username,
          password
        }
      },
      (resp) => {
        if (chrome.runtime.lastError) return;
        if (resp?.shouldPrompt && resp.pending) {
          showSaveBanner(resp.pending);
        }
      }
    );
  }

  function clearCapture() {
    lastTypedPassword = lastTypedUsername = lastReportedKey = "";
  }
  window.addEventListener("pagehide", clearCapture);

  // 持续追踪用户在密码框和账号框的实时输入（支持 SPA 提交后组件立刻销毁的场景）
  document.addEventListener(
    "input",
    (ev) => {
      const target = ev.target;
      if (!(target instanceof HTMLInputElement)) return;
      if (target.type === "password" && !target.value) {
        lastTypedPassword = "";
      } else if (target.type === "password" && target.value) {
        lastTypedPassword = target.value;
        clearTimeout(captureFromContainer.expiry);
        captureFromContainer.expiry = setTimeout(clearCapture, 90000);
        const uEl = findBestUsernameInput(target);
        if (uEl && uEl.value) lastTypedUsername = uEl.value;
      } else if (looksLikeUsernameInput(target)) {
        lastTypedUsername = target.value;
        if (!lastTypedPassword && !lastReportedKey) {
          clearTimeout(captureFromContainer.expiry);
          captureFromContainer.expiry = setTimeout(clearCapture, 90000);
        }
      }
    },
    true
  );

  // 监测传统表单提交
  document.addEventListener(
    "submit",
    (ev) => {
      const form = ev.target instanceof HTMLFormElement ? ev.target : document;
      captureFromContainer(form);
    },
    true
  );

  // 监测现代 SPA 登录按钮点击或回车
  document.addEventListener(
    "click",
    (ev) => {
      const btn = ev.target?.closest?.('button, input[type="submit"], [role="button"]');
      if (!btn) return;
      const label = (btn.innerText || btn.value || btn.getAttribute("aria-label") || "").toLowerCase();
      if (/(log\s*in|sign\s*in|sign\s*up|submit|register|登录|登陆|注册|确定|提交|下一步)/.test(label) || btn.type === "submit") {
        captureFromContainer(btn.form || document);
      }
    },
    true
  );

  document.addEventListener(
    "keydown",
    (ev) => {
      if (ev.key === "Enter" && ev.target instanceof HTMLInputElement && ev.target.type === "password") {
        captureFromContainer(ev.target.form || document);
      }
    },
    true
  );

  // 页面跳转后检查当前标签页是否存在同源待保存凭据（按 tabId 与 origin 严格隔离）
  function checkPendingBannerOnLoad() {
    chrome.runtime.sendMessage({ type: "GET_PENDING_CAPTURE" }, (resp) => {
      if (chrome.runtime.lastError) return;
      const pending = resp?.pending;
      if (!pending) { removeBanner(); return; }
      try {
        const pendingOrigin = pending.origin || new URL(pending.url).origin;
        if (pendingOrigin === location.origin) {
          showSaveBanner(pending);
        }
      } catch (_) {}
    });
  }

  function removeBanner() {
    const existing = document.getElementById(BANNER_HOST_ID);
    if (existing) existing.remove();
  }

  function showSaveBanner(pending) {
    if (pending.origin !== location.origin || Date.now() >= pending.capturedAt + 90000) return;
    if (shownCaptureId === pending.id && document.getElementById(BANNER_HOST_ID)) return;
    shownCaptureId = pending.id;
    removeBanner();
    const host = document.createElement("div");
    host.id = BANNER_HOST_ID;
    host.style.cssText = "position:fixed;top:16px;right:16px;z-index:2147483647;";

    const shadow = host.attachShadow({ mode: "closed" });
    const titleText = pending.isUpdate ? "更新已保存的密码？" : "保存新密码到 VaultKeep？";
    const maskedPwd = "•".repeat(Math.min(Number(pending.passwordLength) || 8, 12));

    shadow.innerHTML = `
      <style>
        .vk-card {
          width: 330px;
          background: #121a23;
          color: #f1f5f9;
          border: 1px solid #2b4c52;
          border-radius: 14px;
          box-shadow: 0 12px 32px rgba(0,0,0,0.38);
          padding: 14px 16px;
          font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "Microsoft YaHei", sans-serif;
          font-size: 13px;
          line-height: 1.45;
        }
        .vk-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px; }
        .vk-brand { font-weight: 700; color: #4fd1c5; font-size: 14px; }
        .vk-close { background: none; border: none; color: #94a3b8; cursor: pointer; font-size: 16px; }
        .vk-meta { background: #1c2733; border-radius: 8px; padding: 8px 10px; margin: 8px 0 12px; }
        .vk-row { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; margin: 2px 0; }
        .vk-label { color: #94a3b8; margin-right: 6px; }
        .vk-actions { display: flex; gap: 8px; }
        .vk-btn {
          flex: 1; border: none; border-radius: 8px; padding: 8px 10px;
          font-weight: 600; cursor: pointer; font-size: 13px;
        }
        .vk-save { background: #1b5e5a; color: #fff; }
        .vk-save:hover { background: #237671; }
        .vk-cancel { background: #273545; color: #cbd5e1; }
        .vk-status { margin-top: 8px; font-size: 12px; color: #4fd1c5; display: none; }
        .vk-status.err { color: #f87171; }
      </style>
      <div class="vk-card">
        <div class="vk-head">
          <span class="vk-brand">VaultKeep · ${titleText}</span>
          <button class="vk-close" id="vk-close" title="关闭">✕</button>
        </div>
        <div class="vk-meta">
          <div class="vk-row"><span class="vk-label">网站</span><span id="vk-site"></span></div>
          <div class="vk-row"><span class="vk-label">账号</span><span id="vk-user"></span></div>
          <div class="vk-row"><span class="vk-label">密码</span><span>${maskedPwd}</span></div>
        </div>
        <div class="vk-actions">
          <button class="vk-btn vk-save" id="vk-save">加密保存</button>
          <button class="vk-btn vk-cancel" id="vk-dismiss">暂不保存</button>
        </div>
        <div class="vk-status" id="vk-status"></div>
      </div>
    `;

    shadow.getElementById("vk-site").textContent = `${pending.origin} · ${pending.vaultName}`;
    shadow.getElementById("vk-user").textContent = pending.username || "（未识别账号）";

    const statusEl = shadow.getElementById("vk-status");
    const saveBtn = shadow.getElementById("vk-save");
    const dismissHandler = () => {
      chrome.runtime.sendMessage({ type: "DISMISS_PENDING_CAPTURE", captureId: pending.id });
      removeBanner();
    };

    shadow.getElementById("vk-close").addEventListener("click", dismissHandler);
    shadow.getElementById("vk-dismiss").addEventListener("click", dismissHandler);
    saveBtn.addEventListener("click", (event) => {
      if (!event.isTrusted) return;
      saveBtn.disabled = true;
      saveBtn.textContent = "正在加密写入...";
      chrome.runtime.sendMessage({ type: "SAVE_CAPTURED_CREDENTIAL", captureId: pending.id, documentToken }, (resp) => {
        statusEl.style.display = "block";
        if (resp?.ok) {
          statusEl.className = "vk-status";
          statusEl.textContent = `✓ ${resp.data?.message || "已安全保存到 VaultKeep 密码库"}`;
          setTimeout(() => host.remove(), 1600);
        } else {
          statusEl.className = "vk-status err";
          statusEl.textContent = `保存失败：${resp?.error || "请先解锁桌面端 VaultKeep"}`;
          saveBtn.disabled = false;
          saveBtn.textContent = "重试保存";
        }
      });
    });

    document.documentElement.appendChild(host);
    setTimeout(() => host.remove(), Math.max(0, pending.capturedAt + 90000 - Date.now()));
  }

  // 接收 popup 发来的一键填表 / 填 TOTP 指令（注入前严格核对 origin 与文档令牌，防切页瞬时跨站误填 C05）
  chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
    if (msg?.type === "REFRESH_PENDING_CAPTURE") {
      checkPendingBannerOnLoad();
      sendResponse({ok:true});
      return false;
    }
    if (msg?.type === "GET_PAGE_CONTEXT") {
      sendResponse({
        ok: true,
        origin: window.location.origin,
        url: window.location.href,
        documentToken
      });
      return true;
    }

    if (msg?.type === "FILL_CREDENTIALS") {
      const { username, password, totpCode, expectedOrigin, expectedDocumentToken } = msg.payload || {};
      // 两个条件必须同时成立：同源 + 同一份文档实例
      const originVerified = !!(expectedOrigin && window.location.origin === expectedOrigin);
      const tokenVerified = !!(expectedDocumentToken && expectedDocumentToken === documentToken);
      if (!originVerified || !tokenVerified) {
        sendResponse({ ok: false, filledCount: 0, error: "页面来源或文档上下文已变化，已安全拦截填充" });
        return true;
      }
      let filledCount = 0;

      const pwInputs = findPasswordInputs(document);
      if (password && pwInputs.length > 0) {
        const pwEl = pwInputs[0];
        setNativeInputValue(pwEl, password);
        filledCount++;
        if (username) {
          const userEl = findBestUsernameInput(pwEl);
          if (userEl) {
            setNativeInputValue(userEl, username);
            filledCount++;
          }
        }
      } else if (username) {
        const allInputs = Array.from(document.querySelectorAll("input"));
        const userEl = allInputs.find(looksLikeUsernameInput);
        if (userEl) {
          setNativeInputValue(userEl, username);
          filledCount++;
        }
      }

      if (totpCode) {
        const allInputs = Array.from(document.querySelectorAll("input"));
        const otpEl = allInputs.find(looksLikeOtpInput);
        if (otpEl) {
          setNativeInputValue(otpEl, totpCode);
          filledCount++;
        }
      }

      sendResponse({ ok: filledCount > 0, filledCount });
      return true;
    }
  });

  checkPendingBannerOnLoad();
  window.addEventListener("pagehide", removeBanner);
  window.addEventListener("pageshow", event => {
    if (event.persisted) checkPendingBannerOnLoad();
  });
})();
