// Chrome Extension MV3 + AntiGem API shim for Android WebView
(function () {
  const pendingCalls = new Map();
  let nextCallId = 1;

  window.__resolveBridgeCall = function (callId, resultJson, errorMsg) {
    const entry = pendingCalls.get(callId);
    if (!entry) return;
    pendingCalls.delete(callId);
    if (errorMsg) {
      entry.reject(new Error(errorMsg));
    } else {
      try {
        entry.resolve(resultJson ? JSON.parse(resultJson) : undefined);
      } catch (e) {
        entry.resolve(resultJson);
      }
    }
  };

  function bridgeAsync(method, payload) {
    return new Promise((resolve, reject) => {
      const callId = 'b_' + (nextCallId++);
      pendingCalls.set(callId, { resolve, reject });
      try {
        window.AndroidBridge.call(callId, method, JSON.stringify(payload || {}));
      } catch (e) {
        pendingCalls.delete(callId);
        reject(e);
      }
    });
  }

  const messageListeners = [];
  const debuggerEventListeners = [];

  window.chrome = {
    runtime: {
      id: 'flow-studio-android-extension',
      onMessage: {
        addListener(fn) {
          if (typeof fn === 'function') messageListeners.push(fn);
        },
        removeListener(fn) {
          const i = messageListeners.indexOf(fn);
          if (i >= 0) messageListeners.splice(i, 1);
        }
      }
    },
    tabs: {
      async query(queryInfo) {
        return bridgeAsync('tabs.query', queryInfo || {});
      },
      async create(createProps) {
        return bridgeAsync('tabs.create', createProps || {});
      },
      async update(tabId, updateProps) {
        return bridgeAsync('tabs.update', { tabId, ...(updateProps || {}) });
      }
    },
    scripting: {
      async executeScript(injection) {
        if (injection.files && injection.files.length) {
          const res = await bridgeAsync('scripting.executeFiles', {
            tabId: injection.target?.tabId || 1,
            files: injection.files
          });
          return [{ result: res }];
        }
        let code = '';
        if (typeof injection.func === 'function') {
          const argsJson = JSON.stringify(injection.args || []);
          code = `(${injection.func.toString()}).apply(null, ${argsJson})`;
        }
        const res = await bridgeAsync('scripting.executeScript', {
          tabId: injection.target?.tabId || 1,
          code
        });
        return [{ result: res }];
      }
    },
    debugger: {
      async attach() { return undefined; },
      async detach() { return undefined; },
      async sendCommand(target, method, params) {
        return bridgeAsync('debugger.sendCommand', { target, method, params });
      },
      onEvent: {
        addListener(fn) { debuggerEventListeners.push(fn); },
        removeListener(fn) {
          const i = debuggerEventListeners.indexOf(fn);
          if (i >= 0) debuggerEventListeners.splice(i, 1);
        }
      }
    },
    storage: {
      local: {
        async get(keys) {
          const out = {};
          const list = Array.isArray(keys) ? keys : (typeof keys === 'string' ? [keys] : Object.keys(keys || {}));
          for (const k of list) {
            const raw = localStorage.getItem('flow_ext_' + k);
            if (raw !== null) {
              try { out[k] = JSON.parse(raw); } catch { out[k] = raw; }
            } else if (keys && typeof keys === 'object' && !Array.isArray(keys) && k in keys) {
              out[k] = keys[k];
            }
          }
          return out;
        },
        async set(items) {
          for (const [k, v] of Object.entries(items || {})) {
            localStorage.setItem('flow_ext_' + k, JSON.stringify(v));
          }
        }
      }
    },
    antigem: {
      writeFile: (opts) => bridgeAsync('antigem.writeFile', opts),
      readFile: (opts) => bridgeAsync('antigem.readFile', opts),
      stat: (opts) => bridgeAsync('antigem.stat', opts),
      listFiles: (opts) => bridgeAsync('antigem.listFiles', opts),
      copyFile: (opts) => bridgeAsync('antigem.copyFile', opts),
      download: (opts) => bridgeAsync('antigem.download', opts),
      automation: (opts) => bridgeAsync('antigem.automation', opts),
      mediaFrame: (opts) => bridgeAsync('antigem.mediaFrame', opts),
      mediaInfo: (opts) => bridgeAsync('antigem.mediaInfo', opts)
    }
  };

  window.__dispatchMcpTool = async function (requestId, tool, argsJson) {
    let args = {};
    try {
      args = argsJson ? JSON.parse(argsJson) : {};
    } catch (e) {
      window.AndroidBridge.onToolResult(requestId, JSON.stringify({ isError: true, error: 'Invalid args JSON: ' + e.message }));
      return;
    }

    let handled = false;
    for (const listener of messageListeners) {
      try {
        const isAsync = listener(
          { type: 'mcp_tool_call', tool, args },
          { id: chrome.runtime.id },
          (response) => {
            window.AndroidBridge.onToolResult(requestId, JSON.stringify(response ?? null));
          }
        );
        if (isAsync) {
          handled = true;
          break;
        }
      } catch (err) {
        window.AndroidBridge.onToolResult(requestId, JSON.stringify({ isError: true, error: err.message }));
        return;
      }
    }
    if (!handled) {
      window.AndroidBridge.onToolResult(requestId, JSON.stringify({ isError: true, error: 'Extension listener not ready' }));
    }
  };
})();
