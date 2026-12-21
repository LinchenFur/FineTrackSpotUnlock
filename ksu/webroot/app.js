"use strict";

(function () {
  let execCounter = 0;
  let activeTab = "lspd";
  let lastLogs = { lspd: "", uwb: "" };
  let toastTimer = null;
  let currentUwbEnabled = false;
  let currentWifiBssid = "";

  function initInsets() {
    if (!window.ksu) {
      return;
    }
    const fn = typeof window.ksu.enableEdgeToEdge === "function"
      ? "enableEdgeToEdge"
      : (typeof window.ksu.enableInsets === "function" ? "enableInsets" : null);
    if (!fn) {
      return;
    }
    const link = document.createElement("link");
    link.rel = "stylesheet";
    link.href = "/internal/insets.css";
    link.onload = function () {
      try {
        window.ksu[fn](true);
        const top = getComputedStyle(document.documentElement).getPropertyValue("--safe-area-inset-top").trim();
        const bottom = getComputedStyle(document.documentElement).getPropertyValue("--safe-area-inset-bottom").trim();
        if (top) document.documentElement.style.setProperty("--safe-top", top);
        if (bottom) document.documentElement.style.setProperty("--safe-bottom", bottom);
      } catch (_) {}
    };
    document.head.appendChild(link);
  }

  function ksuExec(cmd, timeoutMs) {
    const bridge =
      (typeof kernelsu !== "undefined" && kernelsu) ||
      (typeof window.kernelsu !== "undefined" && window.kernelsu) ||
      (typeof window.ksu !== "undefined" && window.ksu) ||
      null;
    if (!bridge || typeof bridge.exec !== "function") {
      return Promise.reject(new Error("KernelSU JS 桥不可用（请在 KernelSU 管理器内打开 WebUI）"));
    }

    const normalize = (out) => ({
      errno: out && out.errno !== undefined ? Number(out.errno) || 0 : 0,
      stdout: out && out.stdout !== undefined ? String(out.stdout) : "",
      stderr: out && out.stderr !== undefined ? String(out.stderr) : "",
    });

    return new Promise((resolve, reject) => {
      let settled = false;
      const done = (r) => { if (!settled) { settled = true; resolve(r); } };
      const fail = (e) => { if (!settled) { settled = true; reject(e); } };

      try {
        const callbackName = "__ftsu_cb_" + Date.now() + "_" + execCounter++;
        globalThis[callbackName] = function (a, b, c) {
          try {
            if (typeof a === "string" && b === undefined && a.trim().startsWith("{")) {
              try {
                done(normalize(JSON.parse(a)));
                return;
              } catch (_) {}
            }
            if (a && typeof a === "object" && "stdout" in a) {
              done(normalize(a));
              return;
            }
            done({
              errno: Number(a) || 0,
              stdout: b === undefined ? "" : String(b),
              stderr: c === undefined ? "" : String(c),
            });
          } finally {
            try { delete globalThis[callbackName]; } catch (_) {}
          }
        };

        const ret = bridge.exec(cmd, "{}", callbackName);
        if (ret && typeof ret.then === "function") {
          Promise.resolve(ret).then((out) => {
            if (out && typeof out === "object") done(normalize(out));
            else if (typeof out === "string") done({ errno: 0, stdout: out, stderr: "" });
            else done({ errno: 0, stdout: "", stderr: "" });
          }).catch(fail);
        } else if (typeof ret === "string") {
          done({ errno: 0, stdout: ret, stderr: "" });
        } else if (ret && typeof ret === "object") {
          done(normalize(ret));
        }

        setTimeout(() => {
          if (!settled) fail(new Error("命令执行超时"));
        }, timeoutMs || 15000);
      } catch (e) {
        fail(e);
      }
    });
  }

  function showToast(msg, isErr) {
    const el = document.getElementById("toast");
    el.textContent = msg;
    el.className = "toast show" + (isErr ? " err" : "");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => {
      el.className = "toast";
    }, 2600);
  }

  function setBadge(id, text, level) {
    const el = document.getElementById(id);
    el.textContent = text;
    el.className = "badge" + (level ? " " + level : "");
  }

  function setText(id, text) {
    document.getElementById(id).textContent = text;
  }

  function splitSections(raw) {
    const sections = {};
    let current = "ROOT";
    sections[current] = [];
    for (const line of String(raw || "").split(/\r?\n/)) {
      const m = line.match(/^===([A-Z0-9_]+)===$/);
      if (m) {
        current = m[1];
        if (!sections[current]) sections[current] = [];
      } else {
        sections[current].push(line);
      }
    }
    const out = {};
    for (const k of Object.keys(sections)) {
      out[k] = sections[k].join("\n").trim();
    }
    return out;
  }

  function parseLspd(logText) {
    const lines = logText ? logText.split(/\r?\n/) : [];
    const mainInit = lines.some((l) => l.includes("[com.google.android.gms] hooks initializing"));
    const uiInit = lines.some((l) => l.includes("[com.google.android.gms.ui] hooks initializing"));
    const klnm = lines.some((l) => l.includes("klnm.N) -> true"));
    const kjia = lines.some((l) => l.includes("kjia.b) -> true"));
    const spotLine = [...lines].reverse().find((l) => l.includes("SpotApi available="));
    const netLine = [...lines].reverse().find((l) => l.includes("account Find Hub settings"));
    const stateLine = [...lines].reverse().find((l) => l.includes("HalfSheet state="));
    const pairLine = [...lines].reverse().find((l) => l.includes("pairing outcome args="));
    const provLine = [...lines].reverse().find((l) => l.includes("ProvisionOutcome status=") || l.includes("ProvisionInitiator."));

    return {
      mainInit,
      uiInit,
      klnm,
      kjia,
      spotApi: spotLine ? spotLine.replace(/^.*SpotApi /, "") : "未触发",
      network: netLine ? netLine.replace(/^.*settings /, "") : "未读取",
      uiState: stateLine ? stateLine.replace(/^.*HalfSheet state=/, "") : (pairLine ? "已触发配对" : "暂无记录"),
      prov: provLine ? provLine.replace(/^.*\] /, "") : "",
    };
  }

  function renderLogTab() {
    const view = document.getElementById("log-view");
    const content = lastLogs[activeTab] || "";
    view.textContent = content || "暂无匹配日志";
  }

  async function refreshAll() {
    const cmd = [
      'echo "===META==="',
      'dumpsys package dev.local.spotunlock 2>/dev/null | grep -E "versionCode|versionName" | head -n 4',
      'echo "PID_GMS=$(pidof com.google.android.gms 2>/dev/null)"',
      'echo "PID_UI=$(pidof com.google.android.gms.ui 2>/dev/null)"',
      'echo "===LSPD_FLAGS==="',
      'grep "FineTrackSpotUnlock" /data/adb/lspd/log/modules_*.log 2>/dev/null | grep -E "hooks initializing|klnm\\.N\\)|kjia\\.b\\)|SpotApi available=|account Find Hub settings|pairing outcome args=" | tail -n 30',
      'echo "===LSPD==="',
      'grep "FineTrackSpotUnlock" /data/adb/lspd/log/modules_*.log 2>/dev/null | tail -n 80',
      'echo "===UWB==="',
      'pm list features 2>/dev/null | grep -q android.hardware.uwb && echo "HW=1" || echo "HW=0"',
      'echo "STATUS=$(cmd uwb status 2>&1)"',
      'echo "CC=$(cmd uwb get-country-code 2>&1)"',
      'echo "SE=$(ls -Z /vendor/etc/uwb/regions.conf 2>&1)"',
      'dumpsys uwb 2>/dev/null | grep -E "Device state =|mCountryCodeStatus:|settings_toggle=" | head -n 6',
      'dumpsys ranging 2>/dev/null | grep -A 3 "technology UWB" | head -n 5',
      'echo "===BSSID==="',
      'echo "BLOCKED=$(settings get global finetrack_spotunlock_blocked_bssids 2>/dev/null)"',
      'cmd wifi status 2>/dev/null | grep -m1 "WifiInfo:"',
      'dumpsys location 2>/dev/null | grep -m1 "last location=Location\\[fused" || dumpsys location 2>/dev/null | grep -m1 "last location=Location\\[network"',
      'echo "===UWBLOG==="',
      'logcat -d -t 500 2>/dev/null | grep -iE "qorvo|UwbServiceCore|UwbCountryCode|regions.conf" | tail -n 50',
    ].join("\n");

    try {
      const res = await ksuExec(cmd, 15000);
      const sec = splitSections(res.stdout);

      const meta = sec.META || "";
      const vNameMatch = meta.match(/versionName=([^\s]+)/);
      const vCodeMatch = meta.match(/versionCode=(\d+)/);
      const pidGms = (meta.match(/PID_GMS=(.*)/) || [])[1] || "未运行";
      const pidUi = (meta.match(/PID_UI=(.*)/) || [])[1] || "未激活";

      const apkLabel = vNameMatch
        ? `v${vNameMatch[1]} (${vCodeMatch ? vCodeMatch[1] : "?"})`
        : "未安装";
      setText("sum-apk", vNameMatch ? `v${vNameMatch[1]}` : "未安装");
      setText("val-apk", apkLabel);
      setText("val-pids", `gms: ${pidGms.trim() || "无"} / ui: ${pidUi.trim() || "休眠"}`);

      const lspdRaw = sec.LSPD || "";
      const lspdFlagsRaw = sec.LSPD_FLAGS || "";
      lastLogs.lspd = lspdRaw;
      const p = parseLspd((lspdFlagsRaw ? lspdFlagsRaw + "\n" : "") + lspdRaw);

      setText("sum-gms", p.mainInit ? "已注入" : "未命中");
      setText("sum-ui", p.uiInit ? "已注入" : (pidUi.trim() ? "未命中" : "待触发"));
      setText("val-gates", `klnm.N=${p.klnm ? "true" : "-"} / kjia.b=${p.kjia ? "true" : "-"}`);
      setText("val-spotapi", p.spotApi);
      setText("val-network", p.network);
      setText("val-pairing", p.prov ? `${p.uiState} (${p.prov})` : p.uiState);

      if (vNameMatch && p.mainInit && p.uiInit) {
        setBadge("badge-spot", "双进程已就绪", "ok");
      } else if (vNameMatch && p.mainInit) {
        setBadge("badge-spot", "主进程已注入", "warn");
      } else {
        setBadge("badge-spot", "需配置/重启 GMS", "err");
      }

      const uwbRaw = sec.UWB || "";
      lastLogs.uwb = sec.UWBLOG || "";
      const hw = /HW=1/.test(uwbRaw);
      const statusText = ((uwbRaw.match(/STATUS=(.*)/) || [])[1] || "").trim();
      const ccText = ((uwbRaw.match(/CC=(.*)/) || [])[1] || "").replace(/^.*=\s*/, "").trim();
      const seText = ((uwbRaw.match(/SE=(.*)/) || [])[1] || "").trim();
      const toggleOn = /settings_toggle=true/.test(uwbRaw);
      const ccStatus = ((uwbRaw.match(/mCountryCodeStatus:\s*(\d+)/) || [])[1] || "-");
      const availMatch = uwbRaw.match(/Availability:\s*(\d+)/);

      const uwbEnabled = /enabled/i.test(statusText);
      const hasVendorCtx = /vendor_configs_file/.test(seText);
      currentUwbEnabled = uwbEnabled;
      document.getElementById("btn-toggle-uwb").textContent = uwbEnabled ? "关闭 UWB" : "启用 UWB";

      setText("sum-uwb", !hw ? "无硬件" : (uwbEnabled ? "已开启" : "已禁用"));
      setText("val-uwb-state", !hw ? "不支持 UWB" : `${statusText || "?"} (开关=${toggleOn ? "开" : "关"}, 状态码=${ccStatus})`);
      setText("val-uwb-cc", ccText || "未知");
      setText("val-uwb-se", hasVendorCtx ? "vendor_configs_file (正常)" : (seText || "异常"));
      setText("val-uwb-ranging", availMatch ? `Availability=${availMatch[1]}` : "未就绪");

      if (!hw) {
        setBadge("badge-uwb", "无 UWB 硬件", "warn");
      } else if (uwbEnabled && hasVendorCtx) {
        setBadge("badge-uwb", "UWB 正常", "ok");
      } else {
        setBadge("badge-uwb", hasVendorCtx ? "UWB 未启用" : "SELinux 标签异常", "err");
      }

      const bssidRaw = sec.BSSID || "";
      const blockedRaw = ((bssidRaw.match(/BLOCKED=(.*)/) || [])[1] || "").replace(/^null$/, "").trim();
      const ssidMatch = bssidRaw.match(/SSID:\s*"([^"]*)"/);
      const bssidMatch = bssidRaw.match(/BSSID:\s*([0-9a-fA-F:]{17})/);
      const locMatch = bssidRaw.match(/Location\[\w+\s+([-0-9.,]+)/);
      currentWifiBssid = bssidMatch ? bssidMatch[1].toLowerCase() : "";

      setText("val-wifi-cur", ssidMatch ? `${ssidMatch[1]} (${currentWifiBssid || "无"})` : (currentWifiBssid || "未连接"));
      setText("val-loc-cur", locMatch ? locMatch[1] : "暂无定位");
      const inputEl = document.getElementById("input-bssids");
      if (document.activeElement !== inputEl) {
        inputEl.value = blockedRaw;
      }
      if (blockedRaw) {
        setBadge("badge-bssid", "已启用过滤", "ok");
      } else {
        setBadge("badge-bssid", "未配置", "");
      }

      renderLogTab();
    } catch (e) {
      showToast(e.message || "状态读取失败", true);
      lastLogs.lspd = String(e.message || e);
      renderLogTab();
    }
  }

  async function runAction(btn, cmd, successMsg) {
    const prev = btn.disabled;
    btn.disabled = true;
    try {
      const res = await ksuExec(cmd, 25000);
      if (res.errno !== 0) {
        showToast((res.stderr || res.stdout || "执行失败").slice(0, 80), true);
      } else {
        showToast(successMsg);
      }
    } catch (e) {
      showToast(e.message || "执行出错", true);
    } finally {
      btn.disabled = prev;
      await refreshAll();
    }
  }

  function bindEvents() {
    document.getElementById("btn-refresh").addEventListener("click", () => {
      refreshAll().then(() => showToast("状态已刷新"));
    });

    document.getElementById("btn-install-apk").addEventListener("click", (e) => {
      runAction(
        e.currentTarget,
        'pm install -r /data/adb/modules/finetrack_spot_unlock/FineTrackSpotUnlock.apk',
        "模块 APK 已安装/更新"
      );
    });

    document.getElementById("btn-restart-gms").addEventListener("click", (e) => {
      runAction(
        e.currentTarget,
        'am force-stop com.google.android.gms && sleep 2',
        "GMS 已重启，请在 LSPosed 中确认作用域含 Google Play 服务"
      );
    });

    document.getElementById("btn-open-findhub").addEventListener("click", (e) => {
      runAction(
        e.currentTarget,
        'monkey -p com.google.android.apps.adm -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1',
        "已尝试打开 Find Hub"
      );
    });

    document.getElementById("btn-fix-uwb").addEventListener("click", (e) => {
      const cmd = [
        'UWB_DIR="/data/adb/modules/BypassRegionalPixel/vendor/etc/uwb"',
        'if [ -d "$UWB_DIR" ]; then chcon -R u:object_r:vendor_configs_file:s0 "$UWB_DIR" 2>/dev/null || :; fi',
        'SRC="$UWB_DIR/regions.conf"; DST="/vendor/etc/uwb/regions.conf"',
        'if [ -f "$SRC" ] && ! ls -Z "$DST" 2>/dev/null | grep -q vendor_configs_file; then',
        '  HAL_PID="$(pidof android.hardware.qorvo.uwb-service 2>/dev/null)"',
        '  if [ -n "$HAL_PID" ]; then nsenter -t "$HAL_PID" -m -- mount -o bind "$SRC" "$DST" 2>/dev/null || :; fi',
        'fi',
        'cmd uwb enable-uwb >/dev/null 2>&1 || :',
        'sleep 2',
      ].join("\n");
      runAction(e.currentTarget, cmd, "已修复 regions.conf 标签并尝试启用 UWB");
    });

    document.getElementById("btn-toggle-uwb").addEventListener("click", (e) => {
      const subCmd = currentUwbEnabled ? "disable-uwb" : "enable-uwb";
      const msg = currentUwbEnabled ? "已触发关闭 UWB" : "已触发启用 UWB";
      runAction(e.currentTarget, `cmd uwb ${subCmd} && sleep 2`, msg);
    });

    document.querySelectorAll(".chip[data-cc]").forEach((chip) => {
      chip.addEventListener("click", () => {
        const cc = chip.getAttribute("data-cc");
        const cmd = cc === "auto"
          ? "cmd uwb force-country-code disabled && sleep 1"
          : `cmd uwb force-country-code enabled ${cc} && sleep 1`;
        runAction(chip, cmd, cc === "auto" ? "已恢复自动 UWB 国家码" : `已设置 UWB 国家码为 ${cc}`);
      });
    });

    document.getElementById("btn-fill-cur-bssid").addEventListener("click", () => {
      if (!currentWifiBssid || currentWifiBssid.length < 15) {
        showToast("未检测到当前连接的 Wi-Fi BSSID", true);
        return;
      }
      const prefix = currentWifiBssid.slice(0, 15);
      const inputEl = document.getElementById("input-bssids");
      const parts = inputEl.value.split(/[,;\s]+/).map((s) => s.trim().toLowerCase()).filter(Boolean);
      if (!parts.includes(prefix)) parts.push(prefix);
      inputEl.value = parts.join(",");
    });

    document.getElementById("btn-save-bssid").addEventListener("click", (e) => {
      const val = document.getElementById("input-bssids").value.trim().replace(/[^0-9a-fA-F:,;\s]/g, "");
      const cmd = val
        ? `settings put global finetrack_spotunlock_blocked_bssids '${val}' && rm -f /data/data/com.google.android.gms/files/nlp_ash /data/data/com.google.android.gms/files/nlp_acd && am force-stop com.google.android.gms && sleep 2`
        : `settings delete global finetrack_spotunlock_blocked_bssids && rm -f /data/data/com.google.android.gms/files/nlp_ash /data/data/com.google.android.gms/files/nlp_acd && am force-stop com.google.android.gms && sleep 2`;
      runAction(e.currentTarget, cmd, val ? "已保存过滤规则并重启 GMS 定位" : "已清空过滤规则并重启 GMS 定位");
    });

    document.getElementById("btn-clear-bssid").addEventListener("click", (e) => {
      document.getElementById("input-bssids").value = "";
      runAction(
        e.currentTarget,
        "settings delete global finetrack_spotunlock_blocked_bssids && rm -f /data/data/com.google.android.gms/files/nlp_ash /data/data/com.google.android.gms/files/nlp_acd && am force-stop com.google.android.gms && sleep 2",
        "已清空 BSSID 过滤"
      );
    });

    document.getElementById("tab-lspd").addEventListener("click", () => {
      activeTab = "lspd";
      document.getElementById("tab-lspd").classList.add("active");
      document.getElementById("tab-uwb").classList.remove("active");
      renderLogTab();
    });

    document.getElementById("tab-uwb").addEventListener("click", () => {
      activeTab = "uwb";
      document.getElementById("tab-uwb").classList.add("active");
      document.getElementById("tab-lspd").classList.remove("active");
      renderLogTab();
    });

    document.getElementById("btn-copy-log").addEventListener("click", async () => {
      const txt = lastLogs[activeTab] || "";
      if (!txt) {
        showToast("当前没有可复制的日志", true);
        return;
      }
      try {
        await navigator.clipboard.writeText(txt);
        showToast("日志已复制到剪贴板");
      } catch (_) {
        showToast("WebView 不支持剪贴板 API", true);
      }
    });

    document.getElementById("btn-clear-bridge").addEventListener("click", () => {
      lastLogs[activeTab] = "";
      renderLogTab();
    });
  }

  document.addEventListener("DOMContentLoaded", () => {
    initInsets();
    bindEvents();
    refreshAll();
  });
})();
